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
 * 用于 GraphRAG 阶段拉取同 postId 全部 chunk（按 position 排序），
 * 供 GraphContextExpander 做邻接 / 标题 / 实体扩展。
 *
 * 过滤机制（关键）：硬过滤靠 metadata.postId = 当前 postId，**headingPath 不是过滤条件**。
 *   - 这里只按 postId 拉同篇所有 chunk（不区分 heading），用于上下文扩展
 *   - headingPath 在 NoopGraphAdapter 里只用来判断"是否同小节"
 *   - size 限制 1000 防止一篇超长文撑爆内存
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class InPostFallbackRetriever {

    private final ElasticsearchClient es;
    private final EsProperties esProps;
    private final RagProperties props;

    public List<RagCandidate> allInPost(long postId) {
        if (!StringUtils.hasText(esProps.getIndex())) return List.of();
        int size = Math.max(1, props.getInPost().getMaxPerPost());
        try {
            SearchResponse<Map> resp = es.search(s -> s
                            .index(esProps.getIndex())
                            .size(size)
                            .query(q -> q.term(t -> t
                                    .field("metadata.postId")
                                    .value(v -> v.stringValue(String.valueOf(postId)))
                            ))
                            .sort(so -> so.field(f -> f.field("metadata.position").order(co.elastic.clients.elasticsearch._types.SortOrder.Asc))),
                    Map.class);
            List<RagCandidate> out = new ArrayList<>();
            for (Hit<Map> hit : resp.hits().hits()) {
                Map source = hit.source();
                if (source == null) continue;
                Map<String, Object> meta = new HashMap<>();
                Object metaObj = source.get("metadata");
                if (metaObj instanceof Map<?, ?> m) {
                    m.forEach((k, v) -> meta.put(String.valueOf(k), v));
                }
                String chunkId = meta.get("chunkId") == null
                        ? postId + "#" + out.size()
                        : String.valueOf(meta.get("chunkId"));
                // Spring AI 写入的正文在顶层 content 字段
                String text = source.get("content") == null
                        ? (source.get("text") == null ? "" : String.valueOf(source.get("text")))
                        : String.valueOf(source.get("content"));
                String sourceType = String.valueOf(meta.getOrDefault("sourceType", "text"));
                String heading = String.valueOf(meta.getOrDefault("headingPath", ""));
                out.add(new RagCandidate(
                        chunkId, postId, text, sourceType, heading, 0.5, 0, meta
                ));
            }
            return out;
        } catch (Exception e) {
            // 与 VectorRetriever / Bm25Retriever 行为不同（那两个 catch 后返回 List.of()）：
            // InPostFallbackRetriever 服务于 SUMMARY / Expand 路径，调用方（SummaryEvidenceSelector /
            // ExpandStage）需要区分"真空"与"系统错误"，因此保留异常信号，让调用方 catch 后走
            // SelectionResult.error(...) 或 trace 标记 "all-in-post-error"。
            // 抛 InPostRetrieveException（自定义类型）而非 IllegalStateException：契约更清晰，
            // 调用方可以精确 catch 而不是 catch 通用 Exception。
            log.warn("allInPost retrieve failed for {}: {}", postId, e.getMessage());
            throw new InPostRetrieveException("allInPost retrieve failed for postId=" + postId, e);
        }
    }
}
