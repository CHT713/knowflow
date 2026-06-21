package com.cht.llm.rag.retrieve;

import co.elastic.clients.elasticsearch.ElasticsearchClient;
import co.elastic.clients.elasticsearch.core.SearchResponse;
import co.elastic.clients.elasticsearch.core.search.Hit;
import com.cht.config.EsProperties;
import com.cht.llm.rag.config.RagProperties;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.document.Document;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.ai.embedding.EmbeddingResponse;
import org.springframework.ai.vectorstore.SearchRequest;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 向量召回。
 *
 * 关键点：
 *   - 优先用 Spring AI 的 SearchRequest.filterExpression 把 postId 过滤下推到 ES；
 *   - filterExpression 不兼容时，fallback 走 ES 原生 knn + postId filter（不是"Java 端过滤"）；
 *   - EmbeddingModel 注入用 ObjectProvider 探针，Bean 名为下列之一即可：
 *       1) openAiEmbeddingModel（Spring AI 默认 OpenAI embedding）
 *       2) embeddingModel（兜底）
 *     Bean 缺失不阻塞启动，只走错误日志 + 关闭 fallback（filterExpression 路径不受影响）。
 *   - ES knn 字段名走 RagProperties.retrieval.embeddingField，默认 "embedding"。
 *   - 每个 candidate 显式写 metadata.__channel=vector，给 HybridFusion 稳定读取。
 *
 * 过滤机制（关键）：硬过滤靠 metadata.postId = 当前 postId，**headingPath 不是过滤条件**。
 *   - postId 决定检索范围（只查当前文章的 chunk）
 *   - headingPath 不参与 ES 检索范围过滤，仅作为返回字段供后续评估 / 扩展 / prompt 使用
 *   - embedding 模型当前配置：text-embedding-v4，1536 维（见 application.yml）
 */
@Slf4j
@Component
public class VectorRetriever implements RagRetriever {

    private final VectorStore vectorStore;
    private final RagProperties props;
    private final ElasticsearchClient es;
    private final EsProperties esProps;
    /** 探针：可能拿不到（Spring AI 没启用 OpenAI / DashScope embedding 客户端时） */
    private final EmbeddingModel embeddingModel;

    public VectorRetriever(VectorStore vectorStore,
                           RagProperties props,
                           ElasticsearchClient es,
                           EsProperties esProps,
                           ObjectProvider<EmbeddingModel> embeddingModelProvider,
                           // Spring 6+ 移除的 ObjectProvider.getIfAvailable(String, Class) 替代方案：
                           // 直接把具名 Bean 注入为可选参数。required = false 让容器里没有时也不报错。
                           @org.springframework.beans.factory.annotation.Autowired(
                                   required = false)
                           @org.springframework.beans.factory.annotation.Qualifier("openAiEmbeddingModel")
                           EmbeddingModel openAiEmbeddingModel) {
        this.vectorStore = vectorStore;
        this.props = props;
        this.es = es;
        this.esProps = esProps;
        // 探针顺序：先 openAiEmbeddingModel（具名注入，可选），再任意唯一 EmbeddingModel；都没有就 null
        EmbeddingModel picked = openAiEmbeddingModel;
        if (picked == null) {
            try {
                picked = embeddingModelProvider.getIfUnique();
            } catch (Exception ignored) { /* multiple or none */ }
        }
        if (picked == null) {
            log.warn("VectorRetriever: no EmbeddingModel bean found. " +
                    "FilterExpression path is still active; ES knn fallback will be disabled.");
        } else {
            log.info("VectorRetriever: EmbeddingModel resolved, knn fallback enabled.");
        }
        this.embeddingModel = picked;
    }

    @Override
    public String channel() { return "vector"; }

    @Override
    public List<RagCandidate> retrieve(long postId, String query, int topK) {
        int k = topK > 0 ? topK : props.getRetrieval().getVectorTopK();
        String filter = "postId == '" + postId + "'";

        // ---- 路径 A：Spring AI filterExpression ----
        try {
            List<Document> docs = vectorStore.similaritySearch(
                    SearchRequest.builder()
                            .query(query)
                            .topK(k)
                            .filterExpression(filter)
                            .build()
            );
            return toCandidates(docs, postId, k, true);
        } catch (Exception e) {
            log.warn("Spring AI filterExpression unsupported, fallback to ES native knn: {}", e.getMessage());
        }

        // ---- 路径 B：ES 原生 knn + postId filter ----
        if (embeddingModel == null) {
            log.error("VectorRetriever fallback needs EmbeddingModel; bean not available, returning empty for postId={}",
                    postId);
            return List.of();
        }
        if (!StringUtils.hasText(esProps.getIndex())) {
            log.error("ES index not configured, vector fallback cannot run; returning empty for postId={}", postId);
            return List.of();
        }
        float[] qvec = embedQuery(query);
        if (qvec.length == 0) {
            log.error("Empty query embedding for postId={}, fallback aborted.", postId);
            return List.of();
        }
        String embeddingFieldRaw = props.getRetrieval().getEmbeddingField();
        final String embeddingField = StringUtils.hasText(embeddingFieldRaw) ? embeddingFieldRaw : "embedding";
        try {
            int fallbackSize = Math.max(k * 5, k);
            SearchResponse<Map> resp = es.search(s -> s
                            .index(esProps.getIndex())
                            .size(fallbackSize)
                            .knn(knn -> knn
                                    .field(embeddingField)
                                    .queryVector(toBoxedArray(qvec))
                                    .k(fallbackSize)
                                    .numCandidates(Math.max(fallbackSize * 10, 100))
                                    .filter(f -> f.term(t -> t
                                            .field("metadata.postId")
                                            .value(v -> v.stringValue(String.valueOf(postId)))
                                    ))
                            ),
                    Map.class);
            return toCandidatesFromHits(resp.hits().hits(), postId, k);
        } catch (Exception ex) {
            log.error("ES native knn fallback failed for postId={}: {}", postId, ex.getMessage());
            return List.of();
        }
    }

    /**
     * 调 EmbeddingModel 把 query 文本转成 float[]。
     * 维度对齐 application.yml 里 spring.ai.openai.embedding.options.dimensions=1536。
     */
    float[] embedQuery(String query) {
        if (query == null || query.isBlank() || embeddingModel == null) {
            return new float[0];
        }
        try {
            EmbeddingResponse resp = embeddingModel.embedForResponse(List.of(query));
            if (resp == null || resp.getResults() == null || resp.getResults().isEmpty()) {
                return new float[0];
            }
            float[] raw = resp.getResults().get(0).getOutput();
            return raw == null ? new float[0] : raw;
        } catch (Exception e) {
            log.warn("EmbeddingModel call failed: {}", e.getMessage());
            return new float[0];
        }
    }

    /** float[] -> List<Float>，匹配 ES Java client 的 queryVector 签名 */
    static List<Float> toBoxedArray(float[] v) {
        List<Float> out = new ArrayList<>(v.length);
        for (float f : v) out.add(f);
        return out;
    }

    private List<RagCandidate> toCandidates(List<Document> docs, long postId, int k, boolean clientGuard) {
        List<RagCandidate> out = new ArrayList<>();
        int rank = 1;
        for (Document d : docs) {
            if (clientGuard && !String.valueOf(postId).equals(String.valueOf(d.getMetadata().get("postId")))) {
                continue;
            }
            Map<String, Object> meta = d.getMetadata() == null ? new HashMap<>() : new HashMap<>(d.getMetadata());
            meta.put("__channel", "vector");
            double score = meta.get("score") instanceof Number n ? n.doubleValue() : 1.0 / rank;
            String sourceType = meta.get("sourceType") == null ? "text" : String.valueOf(meta.get("sourceType"));
            String heading = meta.get("headingPath") == null ? "" : String.valueOf(meta.get("headingPath"));
            String chunkId = meta.get("chunkId") == null
                    ? postId + "#" + rank
                    : String.valueOf(meta.get("chunkId"));
            out.add(new RagCandidate(
                    chunkId, postId, d.getText(), sourceType, heading, score, rank, meta
            ));
            rank++;
            if (rank > k) break;
        }
        return out;
    }

    private List<RagCandidate> toCandidatesFromHits(List<Hit<Map>> hits, long postId, int k) {
        List<RagCandidate> out = new ArrayList<>();
        int rank = 1;
        for (Hit<Map> hit : hits) {
            Map source = hit.source();
            if (source == null) continue;
            Map<String, Object> meta = new HashMap<>();
            Object metaObj = source.get("metadata");
            if (metaObj instanceof Map<?, ?> m) {
                m.forEach((k2, v2) -> meta.put(String.valueOf(k2), v2));
            }
            meta.put("__channel", "vector");
            if (!String.valueOf(postId).equals(String.valueOf(meta.get("postId")))) {
                continue;
            }
            String chunkId = meta.get("chunkId") == null
                    ? postId + "#" + rank
                    : String.valueOf(meta.get("chunkId"));
            String text = source.get("content") == null
                    ? (source.get("text") == null ? "" : String.valueOf(source.get("text")))
                    : String.valueOf(source.get("content"));
            String sourceType = String.valueOf(meta.getOrDefault("sourceType", "text"));
            String heading = String.valueOf(meta.getOrDefault("headingPath", ""));
            double score = hit.score() == null ? 0.0 : hit.score();
            out.add(new RagCandidate(
                    chunkId, postId, text, sourceType, heading, score, rank, meta
            ));
            rank++;
            if (rank > k) break;
        }
        return out;
    }
}
