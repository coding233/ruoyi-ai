package org.ruoyi.openjiuwen.adapter;

import com.openjiuwen.core.foundation.tool.Tool;
import com.openjiuwen.core.foundation.tool.function.AnnotatedToolFactory;
import com.openjiuwen.core.foundation.tool.function.LocalFunction;
import com.openjiuwen.core.runner.Runner;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;

/**
 * 工具适配器：把工具对象注册到 openJiuwen 的 Runner 资源管理器。
 *
 * <p>openJiuwen 的工具模型是 "ToolCard（元数据）+ Tool（执行体）"，
 * 与 ruoyi 现有的 langchain4j {@code @Tool} 体系不同。分三路：
 * <ol>
 *   <li>openJiuwen 原生注解工具：本类用 {@link AnnotatedToolFactory#scan(Object)} 自动扫描注册；</li>
 *   <li>MCP 工具：P1.1 从 mcp_tool_info 读取配置构建 McpTool；</li>
 *   <li>ruoyi 内置 {@code dev.langchain4j @Tool}：P1.1 逐个包装为 LocalFunction，
 *       注解体系不兼容，不能一键转换。</li>
 * </ol>
 *
 * <p>最小闭环阶段（P1）只用 openJiuwen 原生工具验证链路；无工具时注册列表为空，
 * 模型走纯文本流式输出，行为与 langchain4j 版的闲聊路径一致。
 */
@Component
@Slf4j
@RequiredArgsConstructor
public class ToolAdapter {

    /**
     * 把一组 openJiuwen 注解工具对象扫描成 LocalFunction 并注册到 Runner。
     *
     * @param toolObjects 带 {@code @com.openjiuwen.core.foundation.tool.annotation.*} 注解的对象
     * @param agentId     工具归属的 Agent ID
     * @return 实际注册的工具数量
     */
    public int registerAnnotatedTools(List<Object> toolObjects, String agentId) {
        if (toolObjects == null || toolObjects.isEmpty()) {
            return 0;
        }
        List<Tool> tools = new ArrayList<>();
        for (Object obj : toolObjects) {
            try {
                List<LocalFunction> scanned = AnnotatedToolFactory.scan(obj);
                if (scanned != null) {
                    tools.addAll(scanned);
                }
            } catch (Exception e) {
                log.warn("openjiuwen_tool operation=SCAN status=FAILED tool={} errorType={}",
                    obj.getClass().getName(), e.getClass().getName());
            }
        }
        for (Tool tool : tools) {
            try {
                Runner.resourceMgr().addTool(tool, agentId);
            } catch (Exception e) {
                log.warn("openjiuwen_tool operation=REGISTER status=FAILED tool={} errorType={}",
                    tool.getCard().getName(), e.getClass().getName());
            }
        }
        log.info("openjiuwen_tool operation=REGISTER count={} agentId={}", tools.size(), agentId);
        return tools.size();
    }
}
