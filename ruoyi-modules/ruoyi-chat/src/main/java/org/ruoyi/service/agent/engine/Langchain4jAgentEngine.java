package org.ruoyi.service.agent.engine;

import dev.langchain4j.agentic.AgenticServices;
import dev.langchain4j.agentic.supervisor.SupervisorAgent;
import dev.langchain4j.agentic.supervisor.SupervisorResponseStrategy;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.rag.AugmentationRequest;
import dev.langchain4j.rag.AugmentationResult;
import dev.langchain4j.rag.DefaultRetrievalAugmentor;
import dev.langchain4j.rag.RetrievalAugmentor;
import dev.langchain4j.rag.content.Content;
import dev.langchain4j.rag.content.retriever.ContentRetriever;
import dev.langchain4j.rag.query.Metadata;
import dev.langchain4j.rag.query.Query;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.service.tool.ToolProvider;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.ruoyi.agent.ChartGenerationAgent;
import org.ruoyi.agent.ChitChatAgent;
import org.ruoyi.agent.EchartsAgent;
import org.ruoyi.agent.SqlAgent;
import org.ruoyi.agent.WebSearchAgent;
import org.ruoyi.agent.tool.ExecuteSqlQueryTool;
import org.ruoyi.agent.tool.QueryAllTablesTool;
import org.ruoyi.agent.tool.QueryTableSchemaTool;
import org.ruoyi.common.chat.domain.dto.request.ChatRequest;
import org.ruoyi.common.chat.domain.vo.chat.ChatModelVo;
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
import org.ruoyi.argtrace.RagTraceNodeTypes;
import org.ruoyi.argtrace.RagTracePayloadBuilder;
import org.ruoyi.domain.agent.AgentTraceHandle;
import org.ruoyi.domain.vo.agent.AgentVo;
import org.ruoyi.domain.vo.knowledge.KnowledgeInfoVo;
import org.ruoyi.factory.ChatServiceFactory;
import org.ruoyi.mcp.service.core.LangChain4jMcpToolProviderService;
import org.ruoyi.observability.MyAgentListener;
import org.ruoyi.service.chat.AbstractChatService;
import org.ruoyi.service.chat.IChatMessageService;
import org.ruoyi.service.chat.impl.ChatServiceFacade;
import org.ruoyi.service.knowledge.IKnowledgeInfoService;
import org.ruoyi.service.knowledge.retriever.CustomVectorRetriever;
import org.ruoyi.service.retrieval.KnowledgeRetrievalService;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.util.ArrayList;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

/**
 * 默认智能体引擎：原有 Supervisor + 5 个子 Agent 链路，逻辑从 ChatServiceFacade 原样迁移。
 *
 * <p>P0 要求行为零变化：SSE 事件序列、trace 埋点、消息落库、异常文案均保持改造前语义。
 * 迁移期部分工具方法与门面层重复，待 P1 稳定后再抽取公共 Support 类去重。
 */
@Component
@Slf4j
@RequiredArgsConstructor
public class Langchain4jAgentEngine implements AgentEngine {

    private final ChatServiceFactory chatServiceFactory;
    private final LangChain4jMcpToolProviderService langChain4jMcpToolProviderService;
    private final IChatMessageService chatMessageService;
    private final IKnowledgeInfoService knowledgeInfoService;
    private final IChatModelService chatModelService;
    private final KnowledgeRetrievalService knowledgeRetrievalService;
    private final TraceRecordService traceRecordService;
    private final TraceProperties traceProperties;

    @Override
    public String type() {
        return TYPE_LANGCHAIN4J;
    }

    @Override
    public SseEmitter stream(ChatRequest chatRequest, AgentVo agentVo, AgentTraceHandle traceRun) {
        ChatModelVo chatModelVo = chatRequest.getChatModelVo();

        // 配置监督者模型：统一按 providerCode 走对应 AbstractChatService.buildChatModel，
        // 兼容 ZhiPu/QianWen/Ollama/Dify/Coze/CustomApi 等非 OpenAI 协议；默认实现为 OpenAI 兼容。
        AbstractChatService chatService = chatServiceFactory.getOriginalService(chatModelVo.getProviderCode());
        ChatModel plannerModel = chatService.buildChatModel(chatModelVo);

        Long userId = chatRequest.getUserId();
        String sessionId = String.valueOf(chatRequest.getSessionId());

        // Only explicitly configured legacy MCP tools are installed. The old implicit
        // Playwright/filesystem fallback bypassed Harness leases and approvals.
        ToolProvider toolProvider = null;
        if (agentVo.getMcpToolIds() != null && !agentVo.getMcpToolIds().isEmpty()) {
            toolProvider = langChain4jMcpToolProviderService.getToolProvider(agentVo.getMcpToolIds());
        }

        // 构建子 Agent
        var searchAgentBuilder = AgenticServices.agentBuilder(WebSearchAgent.class)
            .chatModel(plannerModel)
            .listener(new MyAgentListener());
        if (toolProvider != null) {
            searchAgentBuilder.toolProvider(toolProvider);
        }
        WebSearchAgent searchAgent = searchAgentBuilder.build();

        // Disk skills previously exposed unrestricted run_shell_command. Coding skills now live
        // behind the Harness catalog, policy engine, and per-call approval flow.
        if (agentVo.getSkillNames() != null && !agentVo.getSkillNames().isEmpty()) {
            log.warn("Legacy shell-backed skills are disabled; use the coding Harness skill runtime");
        }

        // 构建子 Agent 3: SqlAgent - 负责数据库查询
        SqlAgent sqlAgent = AgenticServices.agentBuilder(SqlAgent.class)
            .chatModel(plannerModel)
            .tools(new QueryAllTablesTool(), new QueryTableSchemaTool(), new ExecuteSqlQueryTool())
            .listener(new MyAgentListener())
            .build();

        // 构建子 Agent 4: ChartGenerationAgent - 负责图表生成
        ChartGenerationAgent chartGenerationAgent = AgenticServices.agentBuilder(ChartGenerationAgent.class)
            .chatModel(plannerModel)
            .listener(new MyAgentListener())
            .build();

        // 构建子 Agent 5: EchartsAgent - 负责数据可视化（结合 SQL 查询生成 Echarts 图表）
        EchartsAgent echartsAgent = AgenticServices.agentBuilder(EchartsAgent.class)
            .chatModel(plannerModel)
            .tools(new QueryAllTablesTool(), new QueryTableSchemaTool(), new ExecuteSqlQueryTool())
            .listener(new MyAgentListener())
            .build();

        // 构建子 Agent 6: ChitChatAgent - 简单闲聊兜底,避免无子 Agent 可用时 supervisor 空转
        ChitChatAgent chitChatAgent = AgenticServices.agentBuilder(ChitChatAgent.class)
            .chatModel(plannerModel)
            .build();

        // 构建监督者 Agent - 管理多个子 Agent
        var supervisorBuilder = AgenticServices.supervisorBuilder()
            .chatModel(plannerModel)
            .subAgents(searchAgent, sqlAgent, chartGenerationAgent, echartsAgent, chitChatAgent)
            .supervisorContext("仅当请求是问候或简单闲聊、不需要任何数据、搜索、技能或图表时,才使用 chitChatAgent;"
                + "其余情况必须使用对应的专业 Agent。"
                + "数据库问数交给 SqlAgent；用户已提供完整数据时交给 ChartGenerationAgent。"
                + "数据库转图表可交给 EchartsAgent；用户明确要求先查询再绘图时，先调用 SqlAgent，"
                + "将其 SQL、筛选条件、单位、完整结果行和截断状态传给 ChartGenerationAgent。"
                + "数据查询失败、为空或被截断时，返回限制说明，不得编造图表。"
                + "图表生成后直接结束任务，保留最后结果的 echarts 代码块，不再调用闲聊 Agent 改写。")
            .responseStrategy(SupervisorResponseStrategy.LAST);
        SupervisorAgent supervisor = supervisorBuilder.build();

        // 知识库增强：智能体绑定了知识库时，对 supervisor 输入做一次 RAG 增强（全程唯一一次检索）
        String augmentedInput = augmentAgentInput(chatRequest, agentVo);
        // 组装最终 prompt：系统提示词 → 多轮历史 → RAG 增强后的当前提问
        StringBuilder promptBuilder = new StringBuilder();
        if (StringUtils.isNotBlank(agentVo.getSystemPrompt())) {
            promptBuilder.append(agentVo.getSystemPrompt()).append("\n\n");
        }
        String historyText = formatHistoryMessages(chatRequest.getContextMessages(), chatRequest.getContent());
        if (StringUtils.isNotBlank(historyText)) {
            promptBuilder.append("以下是本次会话的历史对话，请结合上下文理解用户最新提问：\n")
                .append(historyText).append("\n\n");
        }
        promptBuilder.append(augmentedInput);
        String prompt = promptBuilder.toString();

        // 异步执行 supervisor，避免阻塞 HTTP 请求线程导致 SSE 事件被缓冲
        CompletableFuture.runAsync(() -> {
            TraceStreamSpan llmSpan = null;
            try (TraceScope ignored = openTraceScope(traceRun, userId)) {
                llmSpan = startLlmCallSpan(traceRun, chatRequest, "handleAgentChat");
                String result = supervisor.invoke(prompt);
                SseMessageUtils.sendContent(sessionId, result);
                SseMessageUtils.sendDone(sessionId);
                // 保存助手回复到数据库（智能体对话为默认路径后，需在此落库以保留历史）
                if (StringUtils.isNotBlank(result)) {
                    chatMessageService.saveChatMessage(userId, chatRequest.getSessionId(),
                        result, RoleType.ASSISTANT.getName(), chatRequest.getModel());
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
                log.error("chat_operation operation=SUPERVISOR status=FAILED errorType={}", errorType(e));
                SseMessageUtils.sendError(sessionId, ChatServiceFacade.SAFE_CHAT_ERROR_MESSAGE);
            } finally {
                if (llmSpan != null) {
                    llmSpan.detach();
                }
                SseMessageUtils.completeConnection(sessionId);
            }
        });
        return chatRequest.getEmitter();
    }

    /** 智能体对话下的输入增强：绑定知识库时做多知识库 RAG 增强，无知识库时原样返回 content。 */
    private String augmentAgentInput(ChatRequest chatRequest, AgentVo agentVo) {
        String content = chatRequest.getContent();
        List<Long> knowledgeIds = collectKnowledgeIds(chatRequest, agentVo);
        if (knowledgeIds == null || knowledgeIds.isEmpty()) {
            return content;
        }
        try {
            RetrievalAugmentor augmentor = buildMultiKnowledgeAugmentor(knowledgeIds);
            if (augmentor == null) {
                return content;
            }
            UserMessage userMessage = UserMessage.userMessage(content);
            Metadata metadata = Metadata.from(userMessage, chatRequest.getSessionId(), new ArrayList<>());
            AugmentationResult result = augmentor.augment(new AugmentationRequest(userMessage, metadata));
            ChatMessage augmented = result.chatMessage();
            return augmented instanceof UserMessage ? ((UserMessage) augmented).singleText() : content;
        } catch (Exception e) {
            log.warn("chat_rag operation=AUGMENT status=FALLBACK errorType={}", errorType(e));
            return content;
        }
    }

    private List<Long> collectKnowledgeIds(ChatRequest chatRequest, AgentVo agentVo) {
        if (agentVo != null && agentVo.getKnowledgeIds() != null && !agentVo.getKnowledgeIds().isEmpty()) {
            return agentVo.getKnowledgeIds();
        }
        if (StringUtils.isNotBlank(chatRequest.getKnowledgeId())) {
            try {
                return List.of(Long.valueOf(chatRequest.getKnowledgeId()));
            } catch (NumberFormatException ignored) {
            }
        }
        return List.of();
    }

    private RetrievalAugmentor buildMultiKnowledgeAugmentor(List<Long> knowledgeIds) {
        if (knowledgeIds == null || knowledgeIds.isEmpty()) {
            return null;
        }
        List<ContentRetriever> retrievers = new ArrayList<>();
        for (Long kid : knowledgeIds) {
            try {
                KnowledgeInfoVo kb = knowledgeInfoService.queryById(kid);
                if (kb == null) {
                    continue;
                }
                ChatModelVo embModel = chatModelService.selectModelByName(kb.getEmbeddingModel());
                if (embModel == null) {
                    log.warn("knowledge_retriever status=SKIPPED reason=EMBEDDING_MODEL_UNAVAILABLE");
                    continue;
                }
                retrievers.add(new CustomVectorRetriever(knowledgeRetrievalService, kb, embModel));
            } catch (Exception e) {
                log.warn("knowledge_retriever operation=BUILD status=FAILED errorType={}", errorType(e));
            }
        }
        if (retrievers.isEmpty()) {
            return null;
        }
        ContentRetriever composite = retrievers.size() == 1
            ? retrievers.get(0)
            : new CompositeContentRetriever(retrievers);
        return DefaultRetrievalAugmentor.builder()
            .contentRetriever(composite)
            .build();
    }

    private static class CompositeContentRetriever implements ContentRetriever {
        private final List<ContentRetriever> delegates;

        CompositeContentRetriever(List<ContentRetriever> delegates) {
            this.delegates = delegates;
        }

        @Override
        public List<Content> retrieve(Query query) {
            List<CompletableFuture<List<Content>>> futures = delegates.stream()
                .map(r -> CompletableFuture.supplyAsync(() -> {
                    try {
                        List<Content> part = r.retrieve(query);
                        return part == null ? List.<Content>of() : part;
                    } catch (Exception e) {
                        log.warn("knowledge_retriever operation=RETRIEVE status=FAILED errorType={}",
                            errorType(e));
                        return List.<Content>of();
                    }
                })).toList();
            Map<String, Content> unique = new LinkedHashMap<>();
            for (CompletableFuture<List<Content>> future : futures) {
                for (Content content : future.join()) {
                    String key = content.textSegment().metadata().getString("kid") + "|"
                        + content.textSegment().metadata().getString("docId") + "|"
                        + content.textSegment().metadata().getString("fid");
                    if (key.endsWith("null|null|null")) key = content.textSegment().text();
                    unique.putIfAbsent(key, content);
                }
            }
            List<Content> bounded = new ArrayList<>();
            int chars = 0;
            for (Content content : unique.values()) {
                int next = content.textSegment().text().length();
                if (bounded.size() >= 20 || chars + next > 24000) break;
                bounded.add(content);
                chars += next;
            }
            return bounded;
        }
    }

    /** 将上下文消息格式化为多轮对话文本（只接受 String 输入的 Supervisor 使用）。 */
    private String formatHistoryMessages(List<ChatMessage> contextMessages, String currentContent) {
        if (contextMessages == null || contextMessages.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        int limit = contextMessages.size();
        if (limit > 0 && contextMessages.get(limit - 1) instanceof UserMessage) {
            limit--;
        }
        for (int i = 0; i < limit; i++) {
            ChatMessage msg = contextMessages.get(i);
            if (msg instanceof UserMessage userMsg) {
                sb.append("用户: ").append(userMsg.singleText()).append("\n");
            } else if (msg instanceof AiMessage aiMsg) {
                sb.append("助手: ").append(aiMsg.text()).append("\n");
            }
        }
        return sb.toString().trim();
    }

    private TraceScope openTraceScope(AgentTraceHandle traceRun, Long userId) {
        if (traceRun == null) {
            return null;
        }
        return TraceContext.begin(traceRun.getTraceId(), RagTraceNodeTypes.BUSINESS_TYPE_RAG_CHAT,
            traceRun.getBusinessId(), userId, traceRun.getTenantId());
    }

    private TraceStreamSpan startLlmCallSpan(AgentTraceHandle traceRun, ChatRequest chatRequest,
                                             String methodName) {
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
        // 保持 className 与迁移前一致，避免 trace 落库内容出现差异
        node.setClassName(ChatServiceFacade.class.getName());
        node.setMethodName(methodName);
        node.setStatus(TraceConstants.STATUS_RUNNING);
        node.setStartTime(new Date(startMillis));
        node.setInputPayload(RagTracePayloadBuilder.streamInputSummary(chatRequest));

        try {
            traceRecordService.startNode(node);
            TraceContext.pushNode(nodeId);
            return new DefaultTraceStreamSpan(traceRecordService, traceProperties, traceRun.getTraceId(), nodeId, startMillis);
        } catch (Exception e) {
            log.warn("trace_persistence operation=START_NODE status=FAILED traceId={} nodeId={} errorType={}",
                traceRun.getTraceId(), nodeId, errorType(e));
            return null;
        }
    }

    private void finishTraceRun(AgentTraceHandle traceRun, String status, Throwable error) {
        if (traceRun == null || !traceRun.markFinished()) {
            return;
        }
        try {
            traceRecordService.finishRun(traceRun.getTraceId(), status, traceErrorSummary(error),
                new Date(), System.currentTimeMillis() - traceRun.getStartMillis());
        } catch (Exception e) {
            log.warn("trace_persistence operation=FINISH_RUN status=FAILED traceId={} errorType={}",
                traceRun.getTraceId(), errorType(e));
        }
    }

    private String traceErrorSummary(Throwable error) {
        return error == null ? null : "CHAT_OPERATION_FAILED errorType=" + errorType(error);
    }

    private static String errorType(Throwable error) {
        return error == null ? "unknown" : error.getClass().getName();
    }
}
