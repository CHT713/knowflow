package com.cht.llm.rag.image;

import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.stereotype.Component;

/**
 * Caption 默认占位：未接入多模态模型时不让 Bean 缺失。
 */
@Slf4j
@Component
@ConditionalOnMissingBean(value = ImageCaptionClient.class, ignored = NoopImageCaptionClient.class)
public class NoopImageCaptionClient implements ImageCaptionClient {

    @Override
    public CaptionResult caption(String imageUrl) {
        log.warn("NoopImageCaptionClient invoked for {}, returning empty result. " +
                "Provide a real ImageCaptionClient bean to enable image RAG.", imageUrl);
        return new CaptionResult("", 0.0);
    }
}
