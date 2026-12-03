package org.ruoyi.openjiuwen;

import com.openjiuwen.core.foundation.llm.Model;
import com.openjiuwen.core.foundation.llm.schema.AssistantMessageChunk;
import com.openjiuwen.core.foundation.llm.schema.ModelClientConfig;
import com.openjiuwen.core.foundation.llm.schema.ModelRequestConfig;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Iterator;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * P1 最小闭环验证：本地模拟 OpenAI 流式端点，验证 openJiuwen Core 能在本项目的依赖版本下
 * 完成 Model 构建 → stream() → chunk 解析 → 正文拼装。
 *
 * <p>不依赖外部模型、不依赖数据库/Spring 容器，纯 Core 链路自测。
 */
@Tag("dev")
class MinimalLoopTest {

    @Test
    void modelStreamEndToEnd() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat/completions", MinimalLoopTest::handleChat);
        server.start();
        int port = server.getAddress().getPort();

        try {
            ModelClientConfig clientConfig = ModelClientConfig.builder()
                .clientProvider("OpenAI")
                .apiKey("test-key")
                .apiBase("http://127.0.0.1:" + port + "/v1")
                .timeout(30.0)
                .maxRetries(1)
                .verifySsl(false)
                .build();
            ModelRequestConfig requestConfig = ModelRequestConfig.builder()
                .modelName("mock-model")
                .temperature(0.6)
                .topP(0.8)
                .build();
            Model model = new Model(clientConfig, requestConfig);

            Iterator<AssistantMessageChunk> chunks = model.stream("你好，请做个自我介绍");
            StringBuilder full = new StringBuilder();
            int chunkCount = 0;
            while (chunks.hasNext()) {
                AssistantMessageChunk chunk = chunks.next();
                chunkCount++;
                String content = chunk.getContentAsString();
                if (content != null && !content.isEmpty()) {
                    full.append(content);
                }
            }

            assertTrue(chunkCount > 0, "应至少收到一个流式 chunk");
            assertEquals("你好！我是测试助手。", full.toString(),
                "流式正文拼装结果应与 mock 端点返回一致");
        } finally {
            server.stop(0);
        }
    }

    private static void handleChat(HttpExchange exchange) throws IOException {
        String body = "data: {\"id\":\"1\",\"object\":\"chat.completion.chunk\",\"created\":1,"
            + "\"model\":\"mock-model\",\"choices\":[{\"index\":0,\"delta\":{\"role\":\"assistant\","
            + "\"content\":\"你好！\"},\"finish_reason\":null}]}\n\n"
            + "data: {\"id\":\"1\",\"object\":\"chat.completion.chunk\",\"created\":1,"
            + "\"model\":\"mock-model\",\"choices\":[{\"index\":0,\"delta\":{\"content\":\"我是测试助手。\"},"
            + "\"finish_reason\":null}]}\n\n"
            + "data: {\"id\":\"1\",\"object\":\"chat.completion.chunk\",\"created\":1,"
            + "\"model\":\"mock-model\",\"choices\":[{\"index\":0,\"delta\":{},\"finish_reason\":\"stop\"}]}\n\n"
            + "data: [DONE]\n\n";
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
        exchange.sendResponseHeaders(200, bytes.length);
        try (OutputStream os = exchange.getResponseBody()) {
            os.write(bytes);
        }
    }
}
