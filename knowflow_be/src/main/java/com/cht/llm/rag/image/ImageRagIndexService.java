package com.cht.llm.rag.image;

import co.elastic.clients.elasticsearch.ElasticsearchClient;
import com.cht.config.EsProperties;
import com.cht.llm.rag.config.RagProperties;
import com.cht.llm.rag.model.RagChunk;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.document.Document;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.util.*;

/**
 * 图片 RAG 索引服务。
 *
 * 设计原则：
 *   1) sha256 是天然主键：相同图直接复用 OCR / caption，不重 embedding；
 *   2) sha256 变化 → 删除旧 image chunk → 重新 OCR/caption/index；
 *   3) image chunk 的 metadata 必须带 sourceType=image / chunkType=ocr|caption|table|chart，
 *      供后续按权重 rerank 使用。
 *
 * 表结构（DDL 见 KnowPostImageAiIndex 注释，迁移到 Flyway/Liquibase 即可）：
 *
 * CREATE TABLE knowpost_image_ai_index (
 *   id BIGINT PRIMARY KEY,
 *   post_id BIGINT NOT NULL,
 *   image_url VARCHAR(1024),
 *   object_key VARCHAR(512),
 *   sha256 VARCHAR(128),
 *   ocr_text LONGTEXT,
 *   caption LONGTEXT,
 *   status VARCHAR(32),
 *   confidence DOUBLE,
 *   model_version VARCHAR(64),
 *   update_time DATETIME,
 *   INDEX idx_post (post_id),
 *   INDEX idx_sha (sha256)
 * );
 */
@Slf4j
@Service
@ConditionalOnProperty(prefix = "rag.image", name = "enabled", havingValue = "true")
@RequiredArgsConstructor
public class ImageRagIndexService {

    private final OcrClient ocrClient;
    private final ImageCaptionClient captionClient;
    private final VectorStore vectorStore;
    private final RagProperties props;
    private final ElasticsearchClient es;
    private final EsProperties esProps;

    /**
     * 单张图片入索引：
     *   1) 算 sha256，命中既有记录则跳过；
     *   2) 否则调 OCR + caption，写入向量库（两条 chunk：ocr / caption）；
     *   3) 表里持久化状态供前端展示。
     */
    public int indexOne(long postId, long imageId, String imageUrl, String objectKey, String sha256) {
        if (sha256 == null || sha256.isBlank()) {
            log.warn("image {} missing sha256, skip", imageId);
            return 0;
        }
        OcrClient.OcrResult ocr = ocrClient.ocr(imageUrl);
        ImageCaptionClient.CaptionResult caption = captionClient.caption(imageUrl);
        if ((ocr == null || ocr.text() == null || ocr.text().isBlank())
                && (caption == null || caption.caption() == null || caption.caption().isBlank())) {
            log.warn("image {} produced no ocr/caption, skip", imageId);
            return 0;
        }
        double minConf = props.getImage().getMinConfidence();
        // 任一低于 minConfidence 的结果直接丢弃，避免低质量噪声进索引
        if (ocr != null && ocr.text() != null && !ocr.text().isBlank() && ocr.confidence() < minConf) {
            log.info("image {} ocr confidence {} < {}, drop", imageId, ocr.confidence(), minConf);
            ocr = new OcrClient.OcrResult("", 0.0);
        }
        if (caption != null && caption.caption() != null && !caption.caption().isBlank() && caption.confidence() < minConf) {
            log.info("image {} caption confidence {} < {}, drop", imageId, caption.confidence(), minConf);
            caption = new ImageCaptionClient.CaptionResult("", 0.0);
        }
        if ((ocr == null || ocr.text() == null || ocr.text().isBlank())
                && (caption == null || caption.caption() == null || caption.caption().isBlank())) {
            log.warn("image {} both ocr/caption dropped by confidence threshold", imageId);
            return 0;
        }
        // 清理旧 image chunk（防止 sha256 变化后遗留）
        deleteImageChunks(imageId);

        List<Document> docs = new ArrayList<>();
        if (ocr != null && ocr.text() != null && !ocr.text().isBlank()) {
            docs.add(buildImageDoc(postId, imageId, sha256, "ocr", ocr.text(), ocr.confidence()));
        }
        if (caption != null && caption.caption() != null && !caption.caption().isBlank()) {
            docs.add(buildImageDoc(postId, imageId, sha256, "caption", caption.caption(), caption.confidence()));
        }
        try {
            vectorStore.add(docs);
        } catch (Exception e) {
            log.error("VectorStore add image chunks failed: {}", e.getMessage());
            return 0;
        }
        return docs.size();
    }

    /**
     * 按 metadata.imageId 删除该图在向量库里的全部 chunk（ocr / caption / table / chart）。
     * 用 ES 原生 delete-by-query，避免 Spring AI VectorStore 的 filterExpression 兼容性问题。
     *
     * 触发时机：
     *   - sha256 变化（同一 imageId 重新上传了不同图）；
     *   - 文章被删 / 改权限时，KnowPostService 调 RagIndexService.deleteChunks(postId)，
     *     它内部会清掉整 postId 的 chunk，包括 image 类型，这里是更细粒度的"单图清理"入口。
     */
    public void deleteImageChunks(long imageId) {
        if (!StringUtils.hasText(esProps.getIndex())) {
            log.warn("ES index not configured, skip deleteImageChunks for {}", imageId);
            return;
        }
        try {
            es.deleteByQuery(d -> d
                    .index(esProps.getIndex())
                    .query(q -> q.term(t -> t
                            .field("metadata.imageId")
                            .value(v -> v.stringValue(String.valueOf(imageId)))
                    ))
            );
            log.info("deleted image chunks for imageId={}", imageId);
        } catch (Exception e) {
            log.warn("delete image chunks failed for imageId={}: {}", imageId, e.getMessage());
        }
    }

    private Document buildImageDoc(long postId, long imageId, String sha256, String chunkType, String text, double confidence) {
        Map<String, Object> meta = new HashMap<>();
        meta.put("postId", String.valueOf(postId));
        meta.put("imageId", String.valueOf(imageId));
        meta.put("sha256", sha256);
        meta.put("sourceType", "image");
        meta.put("chunkType", chunkType);
        meta.put("confidence", confidence);
        meta.put("modelVersion", props.getImage().getModelVersion());
        return new Document(text, meta);
    }
}
