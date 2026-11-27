package org.ruoyi.service.chat.impl.provider.deepseek;

import dev.langchain4j.data.message.PdfFileContent;

import java.util.Locale;

/**
 * DeepSeek 文件解析 API 的 file_id 内容块占位符工具。
 *
 * <p>LangChain4j 1.17.2 的 OpenAI 兼容序列化器只支持 {@code {"type":"file","file":{...}}}
 * 结构（内联 base64/URL），无法输出 DeepSeek 要求的 {@code {"type":"file","file_id":"..."}}。
 * 因此这里用 {@link PdfFileContent} 携带一个 {@code fileid://<fileId>} 伪 URL 作为占位符，
 * 由 {@link DeepSeekFileBlockHttpClient} 在 HTTP 请求发出前改写成真实的 file 内容块。</p>
 *
 * <p>占位符只在请求序列化层存在，不会发送给模型，也不会保存到数据库。</p>
 */
public final class DeepSeekFileContent {

    /** 伪 URL 协议，用于占位符识别。 */
    public static final String PLACEHOLDER_SCHEME = "fileid://";

    /** 每个请求最多引用的文档数（DeepSeek 官方限制）。 */
    public static final int MAX_FILES_PER_REQUEST = 20;

    private DeepSeekFileContent() {
    }

    /**
     * 由 DeepSeek Files API 返回的 file_id 构造占位内容块。
     */
    public static PdfFileContent placeholder(String fileId) {
        if (fileId == null || fileId.isBlank()) {
            throw new IllegalArgumentException("file_id 不能为空");
        }
        return PdfFileContent.from(PLACEHOLDER_SCHEME + fileId.trim());
    }

    /**
     * 从占位内容块的伪 URL 中还原 file_id；非占位符返回 null。
     */
    public static String fileIdOf(PdfFileContent content) {
        if (content == null || content.pdfFile() == null || content.pdfFile().url() == null) {
            return null;
        }
        String uri = content.pdfFile().url().toString();
        if (!uri.toLowerCase(Locale.ROOT).startsWith(PLACEHOLDER_SCHEME)) {
            return null;
        }
        String fileId = uri.substring(PLACEHOLDER_SCHEME.length());
        return fileId.isBlank() ? null : fileId;
    }
}
