package org.ruoyi.openjiuwen.bridge;

import com.openjiuwen.core.session.stream.TraceSchema;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.ruoyi.common.core.utils.StringUtils;
import org.ruoyi.common.trace.constant.TraceConstants;
import org.ruoyi.common.trace.domain.TraceNode;
import org.ruoyi.common.trace.service.TraceRecordService;
import org.springframework.stereotype.Component;

import java.util.Date;
import java.util.UUID;

/**
 * Trace 桥接器：把 openJiuwen 的 {@link TraceSchema} 事件写进 ruoyi 自建 trace 表。
 *
 * <p>设计要点：
 * <ol>
 *   <li>必须复用统一入口的 traceId（由引擎通过 {@link #begin(String, Long, String, String)} 传入），
 *       这样 openJiuwen 内部事件与门面层的 llm-call span 落在同一条链路；</li>
 *   <li>{@link TraceSchema} 实测只有 type / payload 两个字段，不做过度结构假设；</li>
 *   <li>桥接异常一律内部吞掉，绝不能打断主对话流程——trace 是旁路可观测，不是主链路。</li>
 * </ol>
 */
@Component
@Slf4j
@RequiredArgsConstructor
public class TraceBridge {

    private final TraceRecordService traceRecordService;

    /** 当前请求的 trace 上下文，由引擎在异步线程开始时绑定 */
    private final ThreadLocal<TraceCtx> current = new ThreadLocal<>();

    /** 绑定一次对话的 trace 上下文（异步线程内调用） */
    public void begin(String traceId, Long userId, String businessId, String tenantId) {
        if (StringUtils.isBlank(traceId)) {
            return;
        }
        current.set(new TraceCtx(traceId, userId, businessId, tenantId));
    }

    public void end() {
        current.remove();
    }

    /**
     * 接收一个 openJiuwen trace 事件并落库。
     *
     * <p>该方法被 SSE 消费循环回调，任何异常都在内部消化。
     */
    public void accept(TraceSchema schema) {
        TraceCtx ctx = current.get();
        if (ctx == null || schema == null) {
            return;
        }
        try {
            TraceNode node = new TraceNode();
            node.setTraceId(ctx.traceId);
            node.setNodeId(UUID.randomUUID().toString().replace("-", ""));
            node.setParentNodeId(null);
            node.setDepth(0);
            node.setNodeName(StringUtils.defaultIfBlank(schema.getType(), "openjiuwen-event"));
            node.setNodeType("openjiuwen");
            node.setClassName("com.openjiuwen.core");
            node.setMethodName(StringUtils.defaultIfBlank(schema.getType(), "stream"));
            node.setStatus(TraceConstants.STATUS_SUCCESS);
            node.setStartTime(new Date());
            String payload = schema.getPayload() == null ? null : String.valueOf(schema.getPayload());
            node.setInputPayload(StringUtils.substring(payload, 0, 4000));
            traceRecordService.startNode(node);
        } catch (Exception e) {
            log.warn("openjiuwen_trace operation=WRITE status=FAILED errorType={}", e.getClass().getName());
        }
    }

    private record TraceCtx(String traceId, Long userId, String businessId, String tenantId) {
    }
}
