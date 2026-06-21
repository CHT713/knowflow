package com.cht.storage.api.dto;

import jakarta.validation.constraints.NotBlank;

/**
 * 预签名直传请求。
 */
public record StoragePresignRequest(

        @NotBlank String scene, // knowpost_content | knowpost_image    scene：上传场景
        @NotBlank String postId, // 帖子 ID。
        @NotBlank String contentType, // 文件内容类型
        String ext    // 文件扩展名
) {}