package org.ruoyi.service.chat.impl.provider;


import dev.langchain4j.model.chat.StreamingChatModel;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.openai.OpenAiChatModel;
import dev.langchain4j.model.openai.OpenAiStreamingChatModel;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.ruoyi.common.chat.domain.dto.request.ChatRequest;
import org.ruoyi.common.chat.domain.vo.chat.ChatModelVo;
import org.ruoyi.enums.ChatModeType;
import org.ruoyi.observability.ChatModelListenerProvider;
import org.ruoyi.observability.MyChatModelListener;
import org.ruoyi.service.chat.AbstractChatService;
import org.ruoyi.service.chat.impl.provider.deepseek.DeepSeekFileBlockHttpClient;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;


/**
 * Deepseek服务调用
 *
 * @author xiaoen
 * @date 2026/3/17
 */
@Service
@Slf4j
@RequiredArgsConstructor
public class DeepseekServiceImpl implements AbstractChatService {

    @Override
    public ChatModel buildChatModel(ChatModelVo model) {
        return buildChatModel(model, new ChatRequest());
    }

    @Override
    public ChatModel buildChatModel(ChatModelVo model, ChatRequest request) {
        boolean thinking = Boolean.TRUE.equals(request.getEnableThinking());
        boolean webSearch = Boolean.TRUE.equals(request.getWebSearch());
        var builder = OpenAiChatModel.builder().baseUrl(model.getApiHost()).apiKey(model.getApiKey())
            .modelName(model.getModelName()).listeners(List.of(new MyChatModelListener()))
            .customParameters(customParameters(thinking, webSearch)).returnThinking(thinking)
            .sendThinking(thinking || Boolean.TRUE.equals(request.getReplayThinking()))
            .httpClientBuilder(new DeepSeekFileBlockHttpClient.Builder())
            .timeout(Duration.ofMinutes(3)).maxRetries(0);
        if (thinking) builder.reasoningEffort("high");
        return builder.build();
    }

    @Override
    public StreamingChatModel buildStreamingChatModel(ChatModelVo chatModelVo, ChatRequest chatRequest) {
        boolean thinkingEnabled = Boolean.TRUE.equals(chatRequest.getEnableThinking());
        boolean webSearchEnabled = Boolean.TRUE.equals(chatRequest.getWebSearch());
        boolean replayThinking = thinkingEnabled
            || Boolean.TRUE.equals(chatRequest.getReplayThinking());
        var builder = OpenAiStreamingChatModel.builder()
            .baseUrl(chatModelVo.getApiHost())
            .apiKey(chatModelVo.getApiKey())
            .modelName(chatModelVo.getModelName())
            .listeners(List.of(new MyChatModelListener()))
            .customParameters(customParameters(thinkingEnabled, webSearchEnabled))
            .returnThinking(thinkingEnabled)
            // DeepSeek requires reasoning_content on every later tool-bearing request.
            .sendThinking(replayThinking)
            .parallelToolCalls(true)
            // 请求体改写：把 fileid:// 占位块转换为 DeepSeek 官方 file 内容块
            .httpClientBuilder(new DeepSeekFileBlockHttpClient.Builder())
            .timeout(Duration.ofMinutes(3));
        if (thinkingEnabled) {
            builder.reasoningEffort("high");
        }
        return builder.build();
    }

    /**
     * DeepSeek 服务端工具参数。thinking 始终显式下发（关闭时也发 disabled），
     * 联网工具仅在开关打开时声明，是否真正搜索由模型自主判断。
     * 工具需同时带 type 与 name，字段写法与 DeepSeek 官方文档保持一致。
     */
    static Map<String, Object> customParameters(boolean thinking, boolean webSearch) {
        Map<String, Object> parameters = new HashMap<>();
        parameters.put("thinking", Map.of("type", thinking ? "enabled" : "disabled"));
        if (webSearch) {
            parameters.put("tools", List.of(
                Map.of("type", "deepseek_web_search", "name", "deepseek_web_search"),
                Map.of("type", "deepseek_read_url", "name", "deepseek_read_url")
            ));
        }
        return parameters;
    }


    @Override
    public String getProviderName() {
        return ChatModeType.DEEP_SEEK.getCode();
    }

}
