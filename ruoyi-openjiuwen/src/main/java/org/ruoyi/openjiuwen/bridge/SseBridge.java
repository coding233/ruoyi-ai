package org.ruoyi.openjiuwen.bridge;

import com.openjiuwen.core.foundation.llm.schema.AssistantMessageChunk;
import com.openjiuwen.core.session.stream.TraceSchema;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.ruoyi.common.core.utils.StringUtils;
import org.ruoyi.common.sse.utils.SseMessageUtils;
import org.springframework.stereotype.Component;

import java.util.Iterator;

/**
 * SSE 桥接器：把 openJiuwen 流式返回的 chunk 翻译成 ruoyi 前端既有的 SSE 协议。
 *
 * <p>openJiuwen 的 {@code Model.stream()} 返回同步 {@code Iterator<AssistantMessageChunk>}，
 * 本类负责逐个消费并按类型分流：
 * <ul>
 *   <li>正文 chunk → {@link SseMessageUtils#sendContent(String, String)}</li>
 *   <li>推理 chunk → {@link SseMessageUtils#sendReasoning(String, String)}</li>
 *   <li>trace chunk → 交给 {@link TraceBridge} 写入自建 trace 表</li>
 * </ul>
 *
 * <p>前端无需任何改动，收到的事件序列与 langchain4j 引擎保持一致。
 */
@Component
@Slf4j
@RequiredArgsConstructor
public class SseBridge {

    private final TraceBridge traceBridge;

    /**
     * 消费流式输出，返回拼装后的完整正文（供落库）。
     *
     * @param chunks    openJiuwen 流式迭代器
     * @param sessionId SSE 会话 ID
     */
    public String consume(Iterator<?> chunks, String sessionId) {
        StringBuilder fullContent = new StringBuilder();
        try {
            while (chunks.hasNext()) {
                Object chunk = chunks.next();
                if (chunk instanceof TraceSchema traceSchema) {
                    traceBridge.accept(traceSchema);
                    continue;
                }
                if (!(chunk instanceof AssistantMessageChunk messageChunk)) {
                    continue;
                }
                String reasoning = messageChunk.getReasoningContent();
                if (StringUtils.isNotBlank(reasoning)) {
                    SseMessageUtils.sendReasoning(sessionId, reasoning);
                }
                String content = messageChunk.getContentAsString();
                if (StringUtils.isNotBlank(content)) {
                    SseMessageUtils.sendContent(sessionId, content);
                    fullContent.append(content);
                }
            }
        } catch (Exception e) {
            log.error("openjiuwen_sse operation=CONSUME status=FAILED errorType={}", e.getClass().getName(), e);
            throw e;
        }
        return fullContent.toString();
    }

    /** 供异步线程兜底复用，避免各引擎重复写 completeConnection。 */
    public void complete(String sessionId) {
        SseMessageUtils.completeConnection(sessionId);
    }
}
