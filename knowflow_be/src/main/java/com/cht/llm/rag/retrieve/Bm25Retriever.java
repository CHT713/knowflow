package com.cht.llm.rag.retrieve;

import co.elastic.clients.elasticsearch.ElasticsearchClient;
import co.elastic.clients.elasticsearch.core.SearchResponse;
import co.elastic.clients.elasticsearch.core.search.Hit;
import com.cht.config.EsProperties;
import com.cht.llm.rag.config.RagProperties;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

    /**
     * BM25 召回（关键词召回）。
     *
     * 为什么不走 Spring AI 的 VectorStore？
     *   - Spring AI 默认向量检索对“实体名 / 错误码 / 专有名词”的召回不如 BM25；
     *   - BM25 用 ES 原生 client 直接打 multi_match，可控性更强。
     *
     * 重要：Spring AI 的 ElasticsearchVectorStore 写入的 Document 序列化后，
     * 顶层只有 content 和 metadata 两个字段；正文在 content，标题/小节在 metadata。
     * 因此 BM25 必须查：
     *   - content              ^1
     *   - metadata.title       ^3
     *   - metadata.headingPath ^2
     * 直接打 root-level 的 title/headingPath/text 全部 0 召回，这是 v1 踩过的坑。
     *
     * 过滤机制（关键）：硬过滤靠 metadata.postId = 当前 postId，**headingPath 不是过滤条件**。
     *   - postId 决定检索范围（只查当前文章的 chunk，避免跨文章污染）
     *   - headingPath 只是 BM25 字段命中之一（multi_match 里 ^2 加权），用来打相关章节的标题
     *   - headingPath 还用于：① 同标题上下文扩展；② PromptBuilder 展示结构；③ RetrievalEvaluator 集中度评分
     */
@Slf4j
@Component
@RequiredArgsConstructor
public class Bm25Retriever implements RagRetriever {

    private final ElasticsearchClient es;
    private final EsProperties esProps;
    private final RagProperties props;

    @Override
    public String channel() { return "bm25"; }

    @Override
    public List<RagCandidate> retrieve(long postId, String query, int topK) {
        if (!props.getRetrieval().isEnableBm25()) {
            return List.of();
        }
        if (!StringUtils.hasText(esProps.getIndex()) || !StringUtils.hasText(query)) {
            return List.of();
        }
        int k = topK > 0 ? topK : props.getRetrieval().getBm25TopK();

        try {
            SearchResponse<Map> resp = es.search(s -> s
                            .index(esProps.getIndex())
                            .size(k)
                            .query(q -> q.bool(b -> b
                                    .must(m -> m.multiMatch(mm -> mm
                                            .query(query)
                                            // Spring AI 写入的字段是 content + metadata.*；
                                            // 这里直接命中 metadata 字段名，ES 默认会按 mapping 分析。
                                            .fields("content^1", "metadata.title^3", "metadata.headingPath^2")
                                            .type(co.elastic.clients.elasticsearch._types.query_dsl.TextQueryType.BestFields)
                                    ))
                                    .filter(f -> f.term(t -> t
                                            .field("metadata.postId")
                                            .value(v -> v.stringValue(String.valueOf(postId)))
                                    ))
                            )),
                    Map.class);

            List<RagCandidate> out = new ArrayList<>();
            int rank = 1;
            for (Hit<Map> hit : resp.hits().hits()) {
                Map source = hit.source();
                if (source == null) continue;
                // Spring AI 写入的正文在顶层 content 字段；text 字段是早期 / 兜底命名
                String text = asString(source.get("content"));
                if (text == null) text = asString(source.get("text"));
                Map<String, Object> meta = new HashMap<>();
                Object metaObj = source.get("metadata");
                if (metaObj instanceof Map<?, ?> m) {
                    m.forEach((k2, v2) -> meta.put(String.valueOf(k2), v2));
                }
                // 显式标 channel，给 HybridFusion 稳定读取
                meta.put("__channel", "bm25");
                String chunkId = meta.get("chunkId") == null
                        ? postId + "#" + rank
                        : String.valueOf(meta.get("chunkId"));
                String sourceType = meta.getOrDefault("sourceType", "text").toString();
                String heading = String.valueOf(meta.getOrDefault("headingPath", ""));
                double score = hit.score() == null ? 0.0 : hit.score();
                out.add(new RagCandidate(
                        chunkId, postId, text, sourceType, heading, score, rank, meta
                ));
                rank++;
            }
            return out;
        } catch (Exception e) {
            log.warn("BM25 retrieve failed: {}", e.getMessage());
            return List.of();
        }
    }

    private static String asString(Object o) {
        return o == null ? null : String.valueOf(o);
    }
}
