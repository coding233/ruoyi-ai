package org.ruoyi.controller.chat;

import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.ruoyi.common.chat.domain.dto.request.ChatRequest;
import org.ruoyi.common.core.domain.R;
import org.ruoyi.service.chat.impl.ChatFileService;
import org.ruoyi.service.chat.impl.ChatServiceFacade;
import org.ruoyi.service.chat.impl.provider.deepseek.DeepSeekFileApi;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;


/**
 * 聊天管理
 *
 * @author ageerle@163.com
 * @date 2023-03-01
 */
@Controller
@Slf4j
@RequiredArgsConstructor
@RequestMapping("/chat")
public class ChatController {

    private final ChatServiceFacade chatService;
    private final ChatFileService chatFileService;

    /**
     * 聊天接口
     */
    @PostMapping("/send")
    @ResponseBody
    public SseEmitter sseChat(@RequestBody @Valid ChatRequest chatRequest) {
        return chatService.sseChat(chatRequest);
    }

    /**
     * 上传并解析聊天附件（DeepSeek Files API，purpose=rich_layout_recognition）。
     *
     * <p>前端拿到返回的 fileId 后，在 {@code /chat/send} 请求中通过 {@code fileIds: ["fileId"]}
     * 引用该文档，模型即可基于文档内容作答。</p>
     *
     * @param file  文档，支持 PDF/Word/PPT/图片等，最大 100 MiB
     * @param model 当前对话使用的 DeepSeek 模型名称
     */
    @PostMapping(value = "/file/upload", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    @ResponseBody
    public R<DeepSeekFileApi.UploadedFile> uploadChatFile(
        @RequestPart("file") MultipartFile file,
        @RequestParam("model") String model) {
        try {
            return R.ok(chatFileService.upload(file, model));
        } catch (IllegalArgumentException | IllegalStateException e) {
            // 上传失败原因需要回传给前端（格式不支持、超出大小、厂商返回错误等）。
            log.warn("聊天附件上传失败: model={} filename={} error={}", model,
                file == null ? null : file.getOriginalFilename(), e.getMessage());
            return R.fail(e.getMessage());
        }
    }

}
