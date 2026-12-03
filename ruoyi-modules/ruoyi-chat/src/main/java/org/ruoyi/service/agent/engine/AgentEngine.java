package org.ruoyi.service.agent.engine;

import org.ruoyi.common.chat.domain.dto.request.ChatRequest;
import org.ruoyi.domain.agent.AgentTraceHandle;
import org.ruoyi.domain.vo.agent.AgentVo;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/**
 * 智能体引擎 SPI。
 *
 * <p>编译期隔离：本接口以及 ruoyi-chat 中的任何类都不得引用 {@code com.openjiuwen.*} 类型。
 * 具体实现由各自模块注册为 Spring Bean，门面层按 {@link #type()} 路由。
 */
public interface AgentEngine {

    /** 默认引擎：原有 langchain4j Supervisor 链路 */
    String TYPE_LANGCHAIN4J = "langchain4j";

    /** openJiuwen 引擎，需 openjiuwen.enabled=true 才注册 */
    String TYPE_OPENJIUWEN = "openjiuwen";

    /**
     * 引擎类型标识，对应 agent_info.engine_type。
     */
    String type();

    /**
     * 执行一次智能体对话，结果通过 ChatRequest 中已有的 SseEmitter 推送。
     *
     * @param req   已填充 emitter / userId / tokenValue / chatModelVo / contextMessages 的请求
     * @param agent 智能体配置
     * @param trace 统一链路句柄，可能为 null（trace 关闭时）
     * @return 与 req.getEmitter() 同一个 emitter
     */
    SseEmitter stream(ChatRequest req, AgentVo agent, AgentTraceHandle trace);
}
