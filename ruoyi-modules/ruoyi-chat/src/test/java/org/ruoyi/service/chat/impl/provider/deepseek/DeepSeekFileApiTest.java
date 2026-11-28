package org.ruoyi.service.chat.impl.provider.deepseek;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@Tag("dev")
class DeepSeekFileApiTest {

    @Test
    void markdownUsesUserDataInsteadOfDocumentParsingPurpose() {
        DeepSeekFileApi.ResolvedUpload resolved =
            DeepSeekFileApi.resolveUpload("user-notes.md", "text/markdown");

        assertEquals(DeepSeekFileApi.PURPOSE_USER_DATA, resolved.purpose());
        assertEquals(32L * 1024 * 1024, resolved.maxBytes());
    }

    @Test
    void codeAndSpreadsheetFilesUseUserDataPurpose() {
        assertEquals(DeepSeekFileApi.PURPOSE_USER_DATA,
            DeepSeekFileApi.resolveUpload("Main.java", "text/plain").purpose());
        assertEquals(DeepSeekFileApi.PURPOSE_USER_DATA,
            DeepSeekFileApi.resolveUpload("report.xlsx", "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet").purpose());
        assertEquals(DeepSeekFileApi.PURPOSE_USER_DATA,
            DeepSeekFileApi.resolveUpload("book.epub", "application/epub+zip").purpose());
    }

    @Test
    void commonImagesUseUserDataPurpose() {
        for (String filename : new String[]{"photo.jpg", "shot.png", "anim.gif", "pic.webp"}) {
            assertEquals(DeepSeekFileApi.PURPOSE_USER_DATA,
                DeepSeekFileApi.resolveUpload(filename, "application/octet-stream").purpose(), filename);
        }
        assertEquals(64L * 1024 * 1024,
            DeepSeekFileApi.resolveUpload("shot.png", "image/png").maxBytes());
    }

    @Test
    void documentsAndBmpTiffImagesUseRichLayoutPurpose() {
        for (String filename : new String[]{"report.pdf", "paper.docx", "slides.pptx", "scan.bmp", "scan.tiff"}) {
            assertEquals(DeepSeekFileApi.PURPOSE_RICH_LAYOUT,
                DeepSeekFileApi.resolveUpload(filename, "application/octet-stream").purpose(), filename);
        }
        assertEquals(100L * 1024 * 1024,
            DeepSeekFileApi.resolveUpload("report.pdf", "application/pdf").maxBytes());
    }

    @Test
    void unknownExtensionFallsBackToContentType() {
        assertEquals(DeepSeekFileApi.PURPOSE_USER_DATA,
            DeepSeekFileApi.resolveUpload("document", "text/markdown").purpose());
        assertEquals(DeepSeekFileApi.PURPOSE_RICH_LAYOUT,
            DeepSeekFileApi.resolveUpload("document", "application/pdf").purpose());
    }

    @Test
    void unsupportedFileTypeHasActionableMessage() {
        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
            () -> DeepSeekFileApi.resolveUpload("virus.exe", "application/octet-stream"));

        assertTrue(error.getMessage().contains("不支持的文件类型"));
        assertTrue(error.getMessage().contains(".exe"));
    }
}
