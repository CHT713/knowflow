package com.cht.llm.rag.image;

/**
 * 图片 Caption 客户端抽象。
 * MVP 可以接 Qwen-VL / GPT-4V / 内部多模态模型。
 */
public interface ImageCaptionClient {
    CaptionResult caption(String imageUrl);
    record CaptionResult(String caption, double confidence) {}
}
