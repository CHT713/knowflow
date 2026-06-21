package com.cht.llm.rag.image;

import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Bean;

/**
 * 图片 RAG 客户端装配。
 *
 * 启动要求：
 *   - 缺省 rag.image.enabled=false，不接 OCR / Caption，避免缺 Bean 导致上下文启动失败；
 *   - 当 rag.image.enabled=true 时，OcrClient / ImageCaptionClient 必须有真实实现；
 *     如果用户没提供自己的实现，自动装配 Noop 占位（log 告警，不抛错），
 *     方便 dev 环境先把链路跑通。
 *
 * 真实生产实现：把 PaddleOCR / Qwen-VL 等的 client 注册成 @Bean 即可自动覆盖 Noop。
 */
@Slf4j
@Configuration
public class ImageRagAutoConfig {

    @Bean
    @ConditionalOnMissingBean(OcrClient.class)
    public OcrClient ocrClient() {
        if (Boolean.parseBoolean(System.getProperty("rag.image.enabled", "false"))) {
            log.warn("rag.image.enabled=true but no OcrClient bean found, using NoopOcrClient");
        } else {
            log.info("rag.image disabled, register NoopOcrClient");
        }
        return new NoopOcrClient();
    }

    @Bean
    @ConditionalOnMissingBean(ImageCaptionClient.class)
    public ImageCaptionClient imageCaptionClient() {
        if (Boolean.parseBoolean(System.getProperty("rag.image.enabled", "false"))) {
            log.warn("rag.image.enabled=true but no ImageCaptionClient bean found, using NoopImageCaptionClient");
        } else {
            log.info("rag.image disabled, register NoopImageCaptionClient");
        }
        return new NoopImageCaptionClient();
    }

    /**
     * 是否启用图片 RAG 整体开关。
     * 通过 @ConditionalOnProperty 控制 ImageRagIndexService 是否被注册，
     * 缺省 false，避免在没接入 OCR 时强行启动图片链路。
     */
    @Configuration
    @ConditionalOnProperty(prefix = "rag.image", name = "enabled", havingValue = "true")
    static class Enabled {
        // 这里不显式声明 ImageRagIndexService，让它自带的 @Service + @ConditionalOnProperty 生效即可
    }
}
