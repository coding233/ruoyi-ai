package org.ruoyi.openjiuwen.engine;

import com.openjiuwen.core.foundation.llm.Model;
import com.openjiuwen.core.foundation.llm.schema.BaseMessage;
import com.openjiuwen.core.foundation.llm.schema.SystemMessage;
import com.openjiuwen.core.foundation.llm.schema.UserMessage;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.ruoyi.argtrace.RagTraceNodeTypes;
import org.ruoyi.argtrace.RagTracePayloadBuilder;
import org.ruoyi.common.chat.domain.dto.request.ChatRequest;
import org.ruoyi.common.chat.enums.RoleType;
import org.ruoyi.common.chat.service.chat.IChatModelService;
import org.ruoyi.common.core.utils.StringUtils;
import org.ruoyi.common.sse.utils.SseMessageUtils;
import org.ruoyi.common.trace.config.TraceProperties;
import org.ruoyi.common.trace.constant.TraceConstants;
import org.ruoyi.common.trace.core.DefaultTraceStreamSpan;
import org.ruoyi.common.trace.core.TraceContext;
import org.ruoyi.common.trace.core.TraceScope;
import org.ruoyi.common.trace.core.TraceStreamSpan;
import org.ruoyi.common.trace.domain.TraceNode;
import org.ruoyi.common.trace.service.TraceRecordService;
import org.ruoyi.domain.agent.AgentTraceHandle;
import org.ruoyi.domain.vo.agent.AgentVo;
import org.ruoyi.openjiuwen.adapter.ModelAdapter;
import org.ruoyi.openjiuwen.bridge.SseBridge;
import org.ruoyi.openjiuwen.bridge.TraceBridge;
import org.ruoyi.openjiuwen.config.OpenJiuwenProperties;
import org.ruoyi.service.agent.engine.AgentEngine;
import org.ruoyi.service.chat.IChatMessageService;
import org.ruoyi.service.chat.impl.ChatServiceFacade;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

/**
 * openJiuwen 引擎实现（P1 最小闭环）。
 *
 * <p>链路：{@link ModelAdapter} 构建 Model → 组装 System/User 消息 →
 * {@code Model.stream()} 流式输出 → {@link SseBridge} 推 SSE →
 * {@link TraceBridge} 记录 trace → 落库助手消息。
 *
 * <p>行为对齐 langchain4j 引擎：SSE 事件序列、trace 埋点、异常文案、落库时机一致。
 * 当前为单 Agent 纯文本流；ReActAgent + 工具编排在 P1.1 接入（需先解决依赖版本冲突）。
 */
@Component
@Slf4j
@RequiredArgsConstructor
@ConditionalOnProperty(prefix = "openjiuwen", name = "enabled", havingValue = "true")
public class OpenJiuwenAgentEngine implements AgentEngine {

    private final OpenJiuwenProperties properties;
    private final ModelAdapter modelAdapter;
    private final SseBridge sseBridge;
    private final TraceBridge traceBridge;
    private final IChatMessageService chatMessageService;
    private final TraceRecordService traceRecordService;
    private final TraceProperties traceProperties;

    @Override
    public String type() {
        return TYPE_OPENJIUWEN;
    }

    @Override
    public SseEmitter stream(ChatRequest req, AgentVo agent, AgentTraceHandle traceRun) {
        // 在建立 SSE 输出前完成所有可能抛异常的准备工作，避免连接悬挂
        Model model = modelAdapter.build(req.getChatModelVo());
        List<BaseMessage> messages = buildMessages(req, agent);

        Long userId = req.getUserId();
        String sessionId = String.valueOf(req.getSessionId());

        CompletableFuture.runAsync(() -> {
            TraceStreamSpan llmSpan = null;
            traceBridge.begin(traceRun == null ? null : traceRun.getTraceId(),
                userId, traceRun == null ? null : traceRun.getBusinessId(),
                traceRun == null ? null : traceRun.getTenantId());
            try (TraceScope ignored = openTraceScope(traceRun, userId)) {
                llmSpan = startLlmCallSpan(traceRun, req);
                // openJiuwen 流式输出：Iterator<AssistantMessageChunk>
                String result = sseBridge.consume(model.stream(messages), sessionId);
                SseMessageUtils.sendDone(sessionId);
                if (StringUtils.isNotBlank(result)) {
                    chatMessageService.saveChatMessage(userId, req.getSessionId(),
                        result, RoleType.ASSISTANT.getName(), req.getModel());
                }
                if (llmSpan != null) {
                    llmSpan.finishSuccess(RagTracePayloadBuilder.streamOutputSummary(
                        result == null ? 0 : result.length()));
                }
                finishTraceRun(traceRun, TraceConstants.STATUS_SUCCESS, null);
            } catch (Exception e) {
                if (llmSpan != null) {
                    llmSpan.finishError(e);
                }
                finishTraceRun(traceRun, TraceConstants.STATUS_ERROR, e);
                log.error("openjiuwen_chat operation=STREAM status=FAILED errorType={}", e.getClass().getName(), e);
                SseMessageUtils.sendError(sessionId, ChatServiceFacade.SAFE_CHAT_ERROR_MESSAGE);
            } finally {
                if (llmSpan != null) {
                    llmSpan.detach();
                }
                traceBridge.end();
                sseBridge.complete(sessionId);
            }
        });
        return req.getEmitter();
    }

    /**
     * 组装 openJiuwen 消息：系统提示词 + 多轮历史 + 当前提问。
     * contextMessages 由门面统一构建，末尾已包含当前用户消息，此处不得重复追加。
     */
    private List<BaseMessage> buildMessages(ChatRequest req, AgentVo agent) {
        List<BaseMessage> messages = new ArrayList<>();
        if (agent != null && StringUtils.isNotBlank(agent.getSystemPrompt())) {
            messages.add(new SystemMessage(agent.getSystemPrompt()));
        }
        if (req.getContextMessages() != null) {
            for (ChatMessage msg : req.getContextMessages()) {
                if (msg instanceof dev.langchain4j.data.message.SystemMessage systemMsg) {
                    messages.add(new SystemMessage(systemMsg.text()));
                } else if (msg instanceof dev.langchain4j.data.message.UserMessage userMsg) {
                    messages.add(new UserMessage(userMsg.singleText()));
                } else if (msg instanceof AiMessage aiMsg && StringUtils.isNotBlank(aiMsg.text())) {
                    messages.add(new com.openjiuwen.core.foundation.llm.schema.AssistantMessage(aiMsg.text()));
                }
            }
        }
        // 兜底：仅当门面未构建上下文时（如单测直接调用引擎）才补当前提问。
        if (messages.isEmpty()) {
            messages.add(new UserMessage(StringUtils.defaultIfBlank(req.getContent(), "")));
        }
        return messages;
    }

    private TraceScope openTraceScope(AgentTraceHandle traceRun, Long userId) {
        if (traceRun == null) {
            return null;
        }
        return TraceContext.begin(traceRun.getTraceId(), RagTraceNodeTypes.BUSINESS_TYPE_RAG_CHAT,
            traceRun.getBusinessId(), userId, traceRun.getTenantId());
    }

    private TraceStreamSpan startLlmCallSpan(AgentTraceHandle traceRun, ChatRequest req) {
        if (traceRun == null || StringUtils.isBlank(TraceContext.getTraceId())) {
            return null;
        }
        String nodeId = UUID.randomUUID().toString().replace("-", "");
        long startMillis = System.currentTimeMillis();
        TraceNode node = new TraceNode();
        node.setTraceId(traceRun.getTraceId());
        node.setNodeId(nodeId);
        node.setParentNodeId(TraceContext.currentNodeId());
        node.setDepth(TraceContext.depth());
        node.setNodeName("llm-call");
        node.setNodeType(RagTraceNodeTypes.NODE_LLM_CALL);
        node.setClassName(OpenJiuwenAgentEngine.class.getName());
        node.setMethodName("stream");
        node.setStatus(TraceConstants.STATUS_RUNNING);
        node.setStartTime(new Date(startMillis));
        node.setInputPayload(RagTracePayloadBuilder.streamInputSummary(req));
        try {
            traceRecordService.startNode(node);
            TraceContext.pushNode(nodeId);
            return new DefaultTraceStreamSpan(traceRecordService, traceProperties,
                traceRun.getTraceId(), nodeId, startMillis);
        } catch (Exception e) {
            log.warn("openjiuwen_trace operation=START_NODE status=FAILED errorType={}", e.getClass().getName());
            return null;
        }
    }

    private void finishTraceRun(AgentTraceHandle traceRun, String status, Throwable error) {
        if (traceRun == null || !traceRun.markFinished()) {
            return;
        }
        try {
            traceRecordService.finishRun(traceRun.getTraceId(), status,
                error == null ? null : "CHAT_OPERATION_FAILED errorType=" + error.getClass().getName(),
                new Date(), System.currentTimeMillis() - traceRun.getStartMillis());
        } catch (Exception e) {
            log.warn("openjiuwen_trace operation=FINISH_RUN status=FAILED errorType={}", e.getClass().getName());
        }
    }
}
