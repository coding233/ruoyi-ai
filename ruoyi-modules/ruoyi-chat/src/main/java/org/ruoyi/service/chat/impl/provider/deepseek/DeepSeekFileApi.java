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
import java.util.Locale;
import java.util.Set;
import java.util.UUID;

/**
 * DeepSeek Files API 上传工具类。
 *
 * <p>文档：https://api-docs.deepseek.com/zh-cn/guides/files_api/ 和
 * https://api-docs.deepseek.com/zh-cn/guides/document_parsing/</p>
 *
 * <p>不同文件类型必须使用不同的 {@code purpose}：PDF/Word/PPT 用
 * {@code rich_layout_recognition}，纯文本/表格/电子书/图片用 {@code user_data}。
 * 表单字段 purpose 必须写在 file 之前，这里手工拼接 multipart 以保证字段顺序。</p>
 */
public final class DeepSeekFileApi {

    /** 图片、纯文本、表格与电子书。 */
    public static final String PURPOSE_USER_DATA = "user_data";

    /** 图文混排解析：文字与文档中的图一起交给模型。 */
    public static final String PURPOSE_RICH_LAYOUT = "rich_layout_recognition";

    private static final long MIB = 1024L * 1024L;
    private static final long MAX_USER_DATA_TEXT_BYTES = 32L * MIB;
    private static final long MAX_USER_DATA_IMAGE_BYTES = 64L * MIB;
    private static final long MAX_DOCUMENT_BYTES = 100L * MIB;

    private static final Set<String> RICH_LAYOUT_EXTENSIONS = Set.of(
        "pdf", "doc", "docx", "ppt", "pptx", "bmp", "tiff", "tif");
    private static final Set<String> USER_DATA_IMAGE_EXTENSIONS = Set.of(
        "jpg", "jpeg", "png", "gif", "webp");
    private static final Set<String> USER_DATA_SHEET_EBOOK_EXTENSIONS = Set.of(
        "xls", "xlsx", "epub", "mobi");
    private static final Set<String> USER_DATA_TEXT_EXTENSIONS = Set.of(
        "txt", "md", "markdown", "csv", "json", "jsonl", "yaml", "yml", "xml", "html", "htm",
        "css", "js", "jsx", "ts", "tsx", "vue", "java", "py", "go", "rs", "c", "cpp", "cc",
        "h", "hpp", "cs", "php", "rb", "sql", "sh", "bash", "bat", "cmd", "ps1", "properties",
        "ini", "cfg", "conf", "toml", "log", "diff", "patch", "kt", "swift", "scala", "lua",
        "pl", "r", "m", "mm", "f90", "proto", "graphql", "gradle");

    private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper();
    private static final String BOUNDARY_PREFIX = "----RuoYiDeepSeekFileBoundary";
    /** 上传 120s + 解析 120s，留出余量。 */
    private static final Duration REQUEST_TIMEOUT = Duration.ofMinutes(6);

    private DeepSeekFileApi() {
    }

    /**
     * 上传并解析文件，返回 DeepSeek 分配的 file_id。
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

        String filename = sanitizeFilename(file.getOriginalFilename());
        String contentType = file.getContentType() == null || file.getContentType().isBlank()
            ? "application/octet-stream" : file.getContentType();
        ResolvedUpload resolved = resolveUpload(filename, contentType);
        if (file.getSize() > resolved.maxBytes()) {
            throw new IllegalArgumentException("文件超过 DeepSeek " + resolved.label() + " 上限（"
                + (resolved.maxBytes() / MIB) + " MiB）");
        }

        String endpoint = normalizeEndpoint(apiHost);
        String boundary = BOUNDARY_PREFIX + UUID.randomUUID().toString().replace("-", "");

        try {
            byte[] header = ("--" + boundary + "\r\n"
                + "Content-Disposition: form-data; name=\"purpose\"\r\n\r\n"
                + resolved.purpose() + "\r\n"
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
                json.path("bytes").asLong(file.getSize()), json.path("purpose").asText(resolved.purpose()));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("上传 DeepSeek 文件被中断", e);
        } catch (IOException e) {
            throw new IllegalStateException("上传 DeepSeek 文件失败：" + e.getMessage(), e);
        }
    }

    /**
     * 按文件类型选择 DeepSeek Files API 的 purpose 和大小上限。
     *
     * <p>纯文本、Markdown、CSV、JSON、代码、表格、电子书和常见图片必须用 {@code user_data}；
     * 用 {@code rich_layout_recognition} 上传这些文件会被 DeepSeek 以 400 拒绝。
     * PDF、Word、PPT 以及 BMP/TIFF 图片才使用解析类 purpose。</p>
     */
    static ResolvedUpload resolveUpload(String filename, String contentType) {
        String extension = extensionOf(filename, contentType);
        if (RICH_LAYOUT_EXTENSIONS.contains(extension)) {
            return new ResolvedUpload(PURPOSE_RICH_LAYOUT, MAX_DOCUMENT_BYTES, "文档解析");
        }
        if (USER_DATA_IMAGE_EXTENSIONS.contains(extension)) {
            return new ResolvedUpload(PURPOSE_USER_DATA, MAX_USER_DATA_IMAGE_BYTES, "图片");
        }
        if (USER_DATA_SHEET_EBOOK_EXTENSIONS.contains(extension)
            || USER_DATA_TEXT_EXTENSIONS.contains(extension)) {
            return new ResolvedUpload(PURPOSE_USER_DATA, MAX_USER_DATA_TEXT_BYTES, "文本/表格/电子书");
        }
        throw new IllegalArgumentException("不支持的文件类型："
            + (extension.isBlank() ? contentType : "." + extension)
            + "。支持 PDF/Word/PPT、图片（JPEG/PNG/GIF/WebP/BMP/TIFF）、"
            + "纯文本/Markdown/CSV/JSON/代码文件、XLS/XLSX、EPUB/MOBI");
    }

    private static String extensionOf(String filename, String contentType) {
        String name = filename == null ? "" : filename.toLowerCase(Locale.ROOT);
        int dot = name.lastIndexOf('.');
        if (dot >= 0 && dot < name.length() - 1) {
            return name.substring(dot + 1);
        }
        return extensionFromContentType(contentType == null ? "" : contentType.toLowerCase(Locale.ROOT));
    }

    private static String extensionFromContentType(String contentType) {
        String mime = contentType.split(";", 2)[0].trim();
        return switch (mime) {
            case "text/plain" -> "txt";
            case "text/markdown", "text/x-markdown" -> "md";
            case "text/csv" -> "csv";
            case "application/json" -> "json";
            case "application/xml", "text/xml" -> "xml";
            case "text/html" -> "html";
            case "application/pdf" -> "pdf";
            case "application/msword" -> "doc";
            case "application/vnd.openxmlformats-officedocument.wordprocessingml.document" -> "docx";
            case "application/vnd.ms-powerpoint" -> "ppt";
            case "application/vnd.openxmlformats-officedocument.presentationml.presentation" -> "pptx";
            case "application/vnd.ms-excel" -> "xls";
            case "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet" -> "xlsx";
            case "application/epub+zip" -> "epub";
            case "application/x-mobipocket-ebook" -> "mobi";
            case "image/jpeg" -> "jpg";
            case "image/png" -> "png";
            case "image/gif" -> "gif";
            case "image/webp" -> "webp";
            case "image/bmp" -> "bmp";
            case "image/tiff" -> "tiff";
            default -> "";
        };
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
            case 400 -> "文件无法解析或格式不支持、设有打开密码、purpose 与文件类型不匹配，或表单字段顺序不正确";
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

    /** 文件类型解析结果，供上传时选择 purpose 与大小限制。 */
    record ResolvedUpload(String purpose, long maxBytes, String label) {
    }

    /** 上传结果。字段保持 camelCase，前端可直接使用 fileId。 */
    public record UploadedFile(String fileId, String filename, long bytes, String purpose) {
    }
}
