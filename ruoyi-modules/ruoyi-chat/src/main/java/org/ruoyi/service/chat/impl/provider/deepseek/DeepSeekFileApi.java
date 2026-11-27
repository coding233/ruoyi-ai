package org.ruoyi.service.chat.impl.provider.deepseek;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.web.multipart.MultipartFile;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.UUID;

/**
 * DeepSeek Files API 上传工具类。
 *
 * <p>文档：https://api-docs.deepseek.com/zh-cn/guides/document_parsing/</p>
 *
 * <p>上传时指定 {@code purpose=rich_layout_recognition}（图文混排解析：文字 + 文档中的图），
 * 解析完成后才返回 file_id。表单字段 purpose 必须写在 file 之前，这里手工拼接 multipart
 * 以保证字段顺序。</p>
 */
public final class DeepSeekFileApi {

    /** 图文混排解析：文字与文档中的图片一起交给模型。 */
    public static final String PURPOSE_RICH_LAYOUT = "rich_layout_recognition";

    private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper();
    private static final String BOUNDARY_PREFIX = "----RuoYiDeepSeekFileBoundary";
    /** 上传 120s + 解析 120s，留出余量。 */
    private static final Duration REQUEST_TIMEOUT = Duration.ofMinutes(6);

    private DeepSeekFileApi() {
    }

    /**
     * 上传并解析文档，返回 DeepSeek 分配的 file_id。
     *
     * @param file    前端上传的文件
     * @param apiHost 模型配置中的 api_host，如 https://api.deepseek.com
     * @param apiKey  模型配置中的 api_key
     */
    public static UploadedFile upload(MultipartFile file, String apiHost, String apiKey) {
        if (file == null || file.isEmpty()) {
            throw new IllegalArgumentException("上传文件不能为空");
        }
        if (apiHost == null || apiHost.isBlank() || apiKey == null || apiKey.isBlank()) {
            throw new IllegalStateException("DeepSeek 模型未配置 API Host 或 API Key，请在模型管理中完善配置");
        }
        long maxBytes = 100L * 1024 * 1024;
        if (file.getSize() > maxBytes) {
            throw new IllegalArgumentException("文件超过 DeepSeek 文档解析 100 MiB 上限");
        }

        String endpoint = normalizeEndpoint(apiHost);
        String boundary = BOUNDARY_PREFIX + UUID.randomUUID().toString().replace("-", "");
        String filename = sanitizeFilename(file.getOriginalFilename());
        String contentType = file.getContentType() == null || file.getContentType().isBlank()
            ? "application/octet-stream" : file.getContentType();

        try {
            byte[] header = ("--" + boundary + "\r\n"
                + "Content-Disposition: form-data; name=\"purpose\"\r\n\r\n"
                + PURPOSE_RICH_LAYOUT + "\r\n"
                + "--" + boundary + "\r\n"
                + "Content-Disposition: form-data; name=\"file\"; filename=\"" + filename + "\"\r\n"
                + "Content-Type: " + contentType + "\r\n\r\n").getBytes(StandardCharsets.UTF_8);
            byte[] footer = ("\r\n--" + boundary + "--\r\n").getBytes(StandardCharsets.UTF_8);
            byte[] payload = file.getBytes();
            ByteArrayOutputStream body = new ByteArrayOutputStream(header.length + payload.length + footer.length);
            body.write(header);
            body.write(payload);
            body.write(footer);

            HttpRequest request = HttpRequest.newBuilder(URI.create(endpoint))
                .timeout(REQUEST_TIMEOUT)
                .header("Authorization", "Bearer " + apiKey)
                .header("Content-Type", "multipart/form-data; boundary=" + boundary)
                .header("Accept", "application/json")
                .POST(HttpRequest.BodyPublishers.ofByteArray(body.toByteArray()))
                .build();

            // 不跟随重定向，避免 Authorization 头被带到第三方主机。
            HttpClient client = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(30))
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();
            HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            int status = response.statusCode();
            if (status < 200 || status >= 300) {
                throw new IllegalStateException(describeError(status, response.body()));
            }
            JsonNode json = OBJECT_MAPPER.readTree(response.body());
            String fileId = json.path("id").asText(null);
            if (fileId == null || fileId.isBlank()) {
                throw new IllegalStateException("DeepSeek 文件解析响应缺少 file id");
            }
            return new UploadedFile(fileId, json.path("filename").asText(filename),
                json.path("bytes").asLong(file.getSize()), json.path("purpose").asText(PURPOSE_RICH_LAYOUT));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("上传 DeepSeek 文件被中断", e);
        } catch (IOException e) {
            throw new IllegalStateException("上传 DeepSeek 文件失败：" + e.getMessage(), e);
        }
    }

    /** 兼容 api_host 带 /v1 或 /chat/completions 后缀的配置。 */
    private static String normalizeEndpoint(String apiHost) {
        String host = apiHost.trim();
        while (host.endsWith("/")) {
            host = host.substring(0, host.length() - 1);
        }
        if (host.endsWith("/chat/completions")) {
            host = host.substring(0, host.length() - "/chat/completions".length());
        }
        return host + "/files";
    }

    private static String sanitizeFilename(String original) {
        if (original == null || original.isBlank()) {
            return "document";
        }
        String name = original.replace('\\', '/');
        name = name.substring(name.lastIndexOf('/') + 1);
        return name.replace("\"", "").replace("\r", "").replace("\n", "");
    }

    private static String describeError(int status, String body) {
        String reason = switch (status) {
            case 400 -> "文件无法解析、格式不支持、设有打开密码，或表单字段顺序不正确";
            case 408 -> "上传过慢";
            case 413 -> "文件过大";
            case 429 -> "账号同时进行的文档上传数超过上限（15）";
            case 500 -> "解析结果不完整";
            case 503 -> "服务繁忙，请稍后重试";
            case 504 -> "解析超过时限";
            default -> "未知错误";
        };
        String detail = body == null ? "" : body.substring(0, Math.min(body.length(), 500));
        return "DeepSeek 文件解析失败（HTTP " + status + "）：" + reason
            + (detail.isBlank() ? "" : "；响应：" + detail);
    }

    /** 上传结果。字段保持 camelCase，前端可直接使用 fileId。 */
    public record UploadedFile(String fileId, String filename, long bytes, String purpose) {
    }
}
