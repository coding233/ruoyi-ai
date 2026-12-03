package org.ruoyi.openjiuwen.adapter;

import com.openjiuwen.core.foundation.llm.Model;
import com.openjiuwen.core.foundation.llm.schema.ModelClientConfig;
import com.openjiuwen.core.foundation.llm.schema.ModelRequestConfig;
import lombok.extern.slf4j.Slf4j;
import org.ruoyi.common.chat.domain.vo.chat.ChatModelVo;
import org.ruoyi.common.chat.security.CustomApiCredentialPolicy;
import org.ruoyi.common.core.utils.StringUtils;
import org.springframework.stereotype.Component;

/**
 * 模型配置适配器：把 ruoyi 的 {@link ChatModelVo} 翻译成 openJiuwen 的 {@link Model}。
 *
 * <p>设计要点：
 * <ol>
 *   <li>openJiuwen 把模型拆成"连接配置 + 生成配置"两段，这里按同样的结构组装；</li>
 *   <li>apiBase 必须去掉 /chat/completions 后缀，直接复用 ruoyi 已有的归一化策略，
 *       避免两处实现不一致；</li>
 *   <li>只接受 OpenAI 兼容协议（custom_api），Anthropic/Ollama/Dify/Coze 等协议不同的
 *       直接拒绝，不硬塞进 OpenAI provider 导致运行时报难以定位的错误。</li>
 * </ol>
 *
 * <p>本类只做对象构造，不发起任何模型调用。
 */
@Component
@Slf4j
public class ModelAdapter {

    /** openJiuwen 注册的 OpenAI 兼容 provider 名称，大小写敏感 */
    private static final String OJW_PROVIDER_OPENAI = "OpenAI";

    /**
     * 由 ruoyi 模型配置构建 openJiuwen Model。
     *
     * @param vo 来自 chat_model 表的模型配置
     * @return 可直接用于 {@code Model.stream()} 的对象
     * @throws IllegalArgumentException 协议不兼容或配置缺失
     */
    public Model build(ChatModelVo vo) {
        if (vo == null) {
            throw new IllegalArgumentException("模型配置为空");
        }
        if (StringUtils.isBlank(vo.getApiKey()) || StringUtils.isBlank(vo.getApiHost())) {
            throw new IllegalArgumentException("模型 apiKey / apiHost 未配置");
        }

        // 协议门禁：openJiuwen Core 自带 OpenAI 兼容客户端，其他协议无对应实现。
        // custom_anthropic 走 Anthropic 协议，OpenAI 客户端无法正确拼接路径与鉴权头。
        if (CustomApiCredentialPolicy.ANTHROPIC_PROVIDER.equals(vo.getProviderCode())) {
            throw new IllegalArgumentException("openJiuwen 引擎暂不支持 Anthropic 协议模型");
        }

        String apiBase = CustomApiCredentialPolicy.normalizeBaseUrl(
            CustomApiCredentialPolicy.OPENAI_PROVIDER, vo.getApiHost());

        ModelClientConfig clientConfig = ModelClientConfig.builder()
            .clientProvider(OJW_PROVIDER_OPENAI)
            .apiKey(vo.getApiKey())
            .apiBase(apiBase)
            .timeout(60.0)
            .maxRetries(2)
            .verifySsl(true)
            .build();

        ModelRequestConfig requestConfig = ModelRequestConfig.builder()
            .modelName(vo.getModelName())
            .temperature(0.6)
            .topP(0.8)
            .build();

        log.info("openjiuwen_model operation=BUILD provider={} model={} apiBase={}",
            vo.getProviderCode(), vo.getModelName(), apiBase);
        return new Model(clientConfig, requestConfig);
    }
}
