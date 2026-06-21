package com.cht.storage.api.dto;

import java.util.Map;

/**
 * 预签名直传响应。
 */
public record StoragePresignResponse(
        String objectKey,   // OSS 里的对象路径，也就是文件在 bucket 里的存储 key
        String putUrl,          // putUrl：OSS 的预签名 PUT 上传 URL。
        Map<String, String> headers,      // 前端 PUT 上传时必须带的请求头
        int expiresIn       // 预签名 URL 有效期，单位是秒。
) {}