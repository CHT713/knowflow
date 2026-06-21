package com.cht.llm.rag.image;

import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.stereotype.Component;

/**
 * OCR 默认占位：未接入真实 OCR 时不让 Bean 缺失。
 */
@Slf4j
@Component
@ConditionalOnMissingBean(value = OcrClient.class, ignored = NoopOcrClient.class)
public class NoopOcrClient implements OcrClient {

    @Override
    public OcrResult ocr(String imageUrl) {
        log.warn("NoopOcrClient invoked for {}, returning empty result. " +
                "Provide a real OcrClient bean to enable image RAG.", imageUrl);
        return new OcrResult("", 0.0);
    }
}
