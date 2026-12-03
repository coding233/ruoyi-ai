package org.ruoyi.openjiuwen.config;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Configuration;

/**
 * openJiuwen 模块配置入口。启动类扫描 org.ruoyi 包，无需额外 import。
 */
@Configuration
@EnableConfigurationProperties(OpenJiuwenProperties.class)
public class OpenJiuwenConfiguration {
}
