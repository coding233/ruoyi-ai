package org.ruoyi.domain.agent;

import lombok.Getter;

import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 智能体链路追踪句柄。
 *
 * <p>从 {@code ChatServiceFacade.TraceRunHandle} 提升为 public 顶层类，供不同引擎实现共用。
 * traceId 由统一入口生成，各引擎写入 trace_node 时复用，保证普通对话与智能体对话在同一条链路中可见。
 */
@Getter
public class AgentTraceHandle {

    private final String traceId;
    private final long startMillis;
    private final String businessId;
    private final String tenantId;
    private final AtomicBoolean finished = new AtomicBoolean(false);

    public AgentTraceHandle(String traceId, long startMillis, String businessId, String tenantId) {
        this.traceId = traceId;
        this.startMillis = startMillis;
        this.businessId = businessId;
        this.tenantId = tenantId;
    }

    /**
     * 以原子方式标记 run 已结束，避免重复 finishRun。
     */
    public boolean markFinished() {
        return finished.compareAndSet(false, true);
    }
}
