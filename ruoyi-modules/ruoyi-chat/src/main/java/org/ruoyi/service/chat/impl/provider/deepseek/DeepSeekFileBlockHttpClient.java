package org.ruoyi.service.chat.impl.provider.deepseek;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.langchain4j.http.client.HttpClient;
import dev.langchain4j.http.client.HttpClientBuilder;
import dev.langchain4j.http.client.HttpClientBuilderLoader;
import dev.langchain4j.http.client.HttpRequest;
import dev.langchain4j.http.client.SuccessfulHttpResponse;
import dev.langchain4j.http.client.sse.ServerSentEventParser;
import dev.langchain4j.http.client.sse.ServerSentEventListener;
import lombok.extern.slf4j.Slf4j;

import java.time.Duration;
import java.util.Locale;

/**
 * DeepSeek 文件解析请求改写器。
 *
 * <p>在 LangChain4j 完成请求序列化之后、真正发出 HTTP 请求之前，把由
 * {@link DeepSeekFileContent#placeholder(String)} 生成的占位块：</p>
 *
 * <pre>{@code {"type":"file","file":{"file_data":"fileid://file-api-xxx","filename":"pdf_file"}}}</pre>
 *
 * <p>改写为 DeepSeek 官方文档要求的格式：</p>
 *
 * <pre>{@code {"type":"file","file_id":"file-api-xxx"}}</pre>
 *
 * <p>这样做的好处是聊天链路仍由 LangChain4j 的 OpenAiStreamingChatModel 驱动，
 * 流式输出、深度思考（reasoning_content）、联网搜索工具、监听器与异常处理全部保持原样。</p>
 */
@Slf4j
public class DeepSeekFileBlockHttpClient implements HttpClient {

    private final HttpClient delegate;
    private final ObjectMapper objectMapper;

    public DeepSeekFileBlockHttpClient(HttpClient delegate) {
        this.delegate = delegate;
        this.objectMapper = new ObjectMapper();
    }

    @Override
    public SuccessfulHttpResponse execute(HttpRequest request) {
        return delegate.execute(rewrite(request));
    }

    @Override
    public void execute(HttpRequest request, ServerSentEventParser parser, ServerSentEventListener listener) {
        delegate.execute(rewrite(request), parser, listener);
    }

    /**
     * 仅当请求体包含 fileid:// 占位符时才做 JSON 解析与改写，其他请求零开销透传。
     */
    private HttpRequest rewrite(HttpRequest request) {
        String body = request.body();
        if (body == null || !body.contains(DeepSeekFileContent.PLACEHOLDER_SCHEME)) {
            return request;
        }
        try {
            JsonNode root = objectMapper.readTree(body);
            JsonNode messages = root.get("messages");
            int rewritten = 0;
            if (messages != null && messages.isArray()) {
                for (JsonNode message : messages) {
                    JsonNode content = message.get("content");
                    if (content == null || !content.isArray()) {
                        continue;
                    }
                    for (JsonNode part : content) {
                        if (!part.isObject()) {
                            continue;
                        }
                        ObjectNode partNode = (ObjectNode) part;
                        if (!"file".equals(partNode.path("type").asText())) {
                            continue;
                        }
                        JsonNode file = partNode.get("file");
                        if (file == null || !file.isObject()) {
                            continue;
                        }
                        String fileData = file.path("file_data").asText("");
                        if (!fileData.toLowerCase(Locale.ROOT)
                            .startsWith(DeepSeekFileContent.PLACEHOLDER_SCHEME)) {
                            continue;
                        }
                        String fileId = fileData.substring(DeepSeekFileContent.PLACEHOLDER_SCHEME.length());
                        if (fileId.isBlank()) {
                            continue;
                        }
                        partNode.remove("file");
                        partNode.put("file_id", fileId);
                        rewritten++;
                    }
                }
            }
            if (rewritten == 0) {
                return request;
            }
            log.debug("DeepSeek 文件解析：已改写 {} 个 file 内容块", rewritten);
            return HttpRequest.builder()
                .method(request.method())
                .url(request.url())
                .headers(request.headers())
                .body(objectMapper.writeValueAsString(root))
                .build();
        } catch (Exception e) {
            throw new IllegalStateException("无法构造 DeepSeek 文件解析请求体", e);
        }
    }

    /**
     * 可直接传给 OpenAiStreamingChatModel / OpenAiChatModel 的 builder。
     * 内部委托给 LangChain4j 当前生效的 HTTP 客户端实现（默认 JDK HttpClient）。
     */
    public static final class Builder implements HttpClientBuilder {

        private final HttpClientBuilder delegate;

        public Builder() {
            this(HttpClientBuilderLoader.loadHttpClientBuilder());
        }

        public Builder(HttpClientBuilder delegate) {
            this.delegate = delegate;
        }

        @Override
        public Duration connectTimeout() {
            return delegate.connectTimeout();
        }

        @Override
        public HttpClientBuilder connectTimeout(Duration timeout) {
            delegate.connectTimeout(timeout);
            return this;
        }

        @Override
        public Duration readTimeout() {
            return delegate.readTimeout();
        }

        @Override
        public HttpClientBuilder readTimeout(Duration timeout) {
            delegate.readTimeout(timeout);
            return this;
        }

        @Override
        public HttpClient build() {
            return new DeepSeekFileBlockHttpClient(delegate.build());
        }
    }
}
