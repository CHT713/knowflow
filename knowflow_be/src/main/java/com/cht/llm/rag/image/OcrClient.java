package com.cht.llm.rag.image;

/**
 * 图片 OCR 客户端抽象。MVP 可以接 PaddleOCR / Tesseract / 阿里云 OCR；
 * 这里只定义接口，方便后续切换实现。
 */
public interface OcrClient {
    OcrResult ocr(String imageUrl);
    record OcrResult(String text, double confidence) {}
}
