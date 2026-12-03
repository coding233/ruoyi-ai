package org.ruoyi.openjiuwen.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * openJiuwen 引擎配置，对应 application.yml 中的 openjiuwen.*。
 */
@Data
@ConfigurationProperties(prefix = "openjiuwen")
public class OpenJiuwenProperties {

    /**
     * 引擎总开关。类字段默认 false 是库的安全默认值；生产配置在 application.yml 显式开启。
     * 关闭时 OpenJiuwenAgentEngine 不注册为 Bean，未指定引擎的对话会自动回退 langchain4j。
     */
    private boolean enabled = false;

    /** OTLP 导出端点，P2 使用；为空时仅写自建 trace */
    private String otlpEndpoint = "";

    /** 上下文工程配置，P2 使用 */
    private Context context = new Context();

    @Data
    public static class Context {
        /** 上下文压缩阈值 */
        private double compressionThreshold = 0.8;
    }
}
