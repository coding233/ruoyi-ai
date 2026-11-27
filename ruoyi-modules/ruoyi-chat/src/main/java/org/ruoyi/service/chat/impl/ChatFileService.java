package org.ruoyi.service.chat.impl;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.ruoyi.common.chat.domain.vo.chat.ChatModelVo;
import org.ruoyi.common.chat.service.chat.IChatModelService;
import org.ruoyi.common.core.utils.StringUtils;
import org.ruoyi.enums.ChatModeType;
import org.ruoyi.service.chat.impl.provider.deepseek.DeepSeekFileApi;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;

/**
 * 聊天附件服务：把文件上传到模型厂商的文件解析 API，返回可用于对话引用的 file_id。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ChatFileService {

    private final IChatModelService chatModelService;

    /**
     * 使用指定模型的 API 凭据上传文档并按 rich_layout_recognition 方式解析。
     *
     * @param file  上传的文档
     * @param model 模型名称，需为 deepseek 供应商下的模型
     */
    public DeepSeekFileApi.UploadedFile upload(MultipartFile file, String model) {
        if (StringUtils.isBlank(model)) {
            throw new IllegalArgumentException("上传文件解析必须指定模型");
        }
        ChatModelVo modelVo = chatModelService.selectModelByName(model);
        if (modelVo == null) {
            throw new IllegalArgumentException("模型不存在：" + model);
        }
        if (!ChatModeType.DEEP_SEEK.getCode().equalsIgnoreCase(modelVo.getProviderCode())) {
            throw new IllegalArgumentException("文件解析仅支持 DeepSeek 模型，当前模型供应商为："
                + modelVo.getProviderCode());
        }
        log.info("chat_file_upload model={} filename={} size={}", model,
            file.getOriginalFilename(), file.getSize());
        return DeepSeekFileApi.upload(file, modelVo.getApiHost(), modelVo.getApiKey());
    }
}
