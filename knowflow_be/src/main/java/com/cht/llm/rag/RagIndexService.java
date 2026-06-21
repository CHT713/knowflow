package com.cht.llm.rag;

import co.elastic.clients.elasticsearch.ElasticsearchClient;
import co.elastic.clients.elasticsearch.core.SearchResponse;
import co.elastic.clients.elasticsearch.core.search.Hit;
import com.cht.config.EsProperties;
import com.cht.knowpost.mapper.KnowPostMapper;
import com.cht.knowpost.model.KnowPostDetailRow;
import com.cht.llm.rag.chunk.MarkdownChunker;
import com.cht.llm.rag.memory.RagPostSummaryService;
import com.cht.llm.rag.model.RagChunk;
import lombok.RequiredArgsConstructor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.document.Document;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;
import org.springframework.web.client.RestTemplate;

import java.util.*;

/**
 * RAG 索引构建服务。
 *
 * 改造要点（按既定方案的第一步 + 第二步）：
 *   1) 切块逻辑抽出到 MarkdownChunker，参数走 RagProperties；
 *   2) 文章变 private / deleted / 不存在，必须先清旧 chunk，再 return；
 *      避免 RAG 还能答出旧内容（这是 P0 安全隐患，面试会被问）；
 *   3) 暴露 deleteChunks(postId) 供 KnowPostService 在改权限/删除时同步清理；
 *      MVP 同步清，后续可换 Outbox 异步化。
 */
@Service
@RequiredArgsConstructor
public class RagIndexService {
    private static final Logger log = LoggerFactory.getLogger(RagIndexService.class);

    private final VectorStore vectorStore;
    private final KnowPostMapper knowPostMapper;
    private final ElasticsearchClient es;
    private final EsProperties esProps;
    private final MarkdownChunker markdownChunker;
    private final RagPostSummaryService postSummaryService;

    /**
     * 注入 RagConfig 里配置的 ragFetchRestTemplate（带 connect/read timeout）。
     * 非 final 字段因为 Lombok @RequiredArgsConstructor 不支持 @Qualifier on constructor。
     * 字段注入不影响 Spring 容器装配。
     */
    @Autowired
    @Qualifier("ragFetchRestTemplate")
    private RestTemplate http;

    /** 问答前保障索引存在；指纹未变则跳过 */
    public void ensureIndexed(long postId) {
        reindexSinglePost(postId);
    }

    /**
     * 对单篇知文重建索引。
     * 关键安全逻辑：知文不存在 / 非公开 / 非已发布时，必须清理旧 chunk。
     * 这保证 RAG 不会因为历史切片残留而“泄漏”已下线内容。
     */
    public int reindexSinglePost(long postId) {
        KnowPostDetailRow row = knowPostMapper.findDetailById(postId);
        if (row == null
                || !"published".equalsIgnoreCase(row.getStatus())
                || !"public".equalsIgnoreCase(row.getVisible())) {
            log.warn("Post {} unavailable (null/private/deleted), purge old chunks", postId);
            deleteChunks(postId);
            return 0;
        }
        if (!StringUtils.hasText(row.getContentUrl())) {
            log.warn("Post {} missing contentUrl, purge old chunks", postId);
            deleteChunks(postId);
            return 0;
        }

        // 指纹命中 → 跳过
        String currentSha = row.getContentSha256();
        String currentEtag = row.getContentEtag();
        if (isUpToDate(postId, currentSha, currentEtag)) {
            if (!postSummaryService.isDocumentSummaryUpToDate(postId, currentSha)) {
                String text = fetchContent(row.getContentUrl());
                postSummaryService.refreshDocumentSummary(postId, currentSha, row.getTitle(), text);
            }
            log.info("Post {} already indexed with same fingerprint, skip", postId);
            return 0;
        }

        String text = fetchContent(row.getContentUrl());
        if (!StringUtils.hasText(text)) {
            log.warn("Post {} content empty", postId);
            deleteChunks(postId);
            return 0;
        }

        // 用 MarkdownChunker 切块
        List<RagChunk> chunks = markdownChunker.chunk(postId, text);
        if (chunks.isEmpty()) {
            log.warn("Post {} produced 0 chunk after chunking", postId);
            deleteChunks(postId);
            postSummaryService.refreshDocumentSummary(postId, row.getContentSha256(), row.getTitle(), text);
            return 0;
        }

        // 先清旧 chunk 再写新 chunk（幂等）
        deleteChunks(postId);
        List<Document> docs = toDocuments(chunks, row);
        try {
            vectorStore.add(docs);
            postSummaryService.refreshDocumentSummary(postId, row.getContentSha256(), row.getTitle(), text);
        } catch (Exception e) {
            log.error("VectorStore add failed: {}", e.getMessage());
            return 0;
        }
        return docs.size();
    }

    /**
     * 公开方法：按 postId 删除全部 RAG chunk。
     * 供 KnowPostService 在 updateVisibility / delete 时调用，做兜底清理。
     * MVP 同步清；如果未来切到 Outbox 异步化，把这里换成发事件即可。
     */
    public void deleteChunks(long postId) {
        deleteExistingChunks(postId);
        postSummaryService.deleteByPostId(postId);
    }

    // -------- internals --------

    private List<Document> toDocuments(List<RagChunk> chunks, KnowPostDetailRow row) {
        List<Document> docs = new ArrayList<>(chunks.size());
        for (RagChunk c : chunks) {
            Map<String, Object> meta = new HashMap<>();
            meta.put("postId", String.valueOf(c.postId()));
            meta.put("chunkId", c.chunkId());
            meta.put("position", c.position());
            meta.put("headingPath", safeMetadataValue(c.headingPath()));
            meta.put("prevChunkId", c.prevChunkId() == null ? "" : c.prevChunkId());
            meta.put("nextChunkId", c.nextChunkId() == null ? "" : c.nextChunkId());
            meta.put("contentEtag", safeMetadataValue(row.getContentEtag()));
            meta.put("contentSha256", safeMetadataValue(row.getContentSha256()));
            meta.put("contentUrl", safeMetadataValue(row.getContentUrl()));
            meta.put("title", safeMetadataValue(row.getTitle()));
            // 当前真实情况：默认所有 chunk 的 sourceType 都是 "text"。
            // 升级（rag.chunk.strategy = structural*）：由 MarkdownChunker 在 headingPath 末尾追加
            //   [table] / [code] / [image-caption] / PARENT/ 标记；
            // RagIndexService 在这里读标记写到 ES metadata.sourceType，
            //   后续 RetrievalEvaluator / Graph 扩展可以按 sourceType 走权重。
            meta.put("sourceType", resolveSourceType(c.headingPath()));
            docs.add(new Document(c.text(), meta));
        }
        return docs;
    }

    private static String resolveSourceType(String headingPath) {
        if (headingPath == null) return "text";
        if (headingPath.contains("[table]")) return "table";
        if (headingPath.contains("[code]")) return "code";
        if (headingPath.contains("[image-caption]")) return "image-caption";
        if (headingPath.startsWith("PARENT/")) return "parent";
        return "text";
    }

    private static String safeMetadataValue(String value) {
        return value == null ? "" : value;
    }

    /**
     * 指纹判断：抽查 1 条已索引文档的 SHA256/ETag 是否一致。
     */
    private boolean isUpToDate(long postId, String currentSha, String currentEtag) {
        try {
            if (!StringUtils.hasText(esProps.getIndex())) return false;
            SearchResponse<Map> resp = es.search(s -> s
                            .index(esProps.getIndex())
                            .size(1)
                            .query(q -> q.term(t -> t
                                    .field("metadata.postId")
                                    .value(v -> v.stringValue(String.valueOf(postId))))),
                    Map.class);
            List<Hit<Map>> hits = resp.hits().hits();
            if (hits == null || hits.isEmpty()) return false;
            Map source = hits.getFirst().source();
            if (source == null) return false;
            Object metaObj = source.get("metadata");
            if (!(metaObj instanceof Map<?, ?> meta)) return false;

            String indexedSha = asString(meta.get("contentSha256"));
            String indexedEtag = asString(meta.get("contentEtag"));
            if (StringUtils.hasText(currentSha) && StringUtils.hasText(indexedSha)) {
                return Objects.equals(currentSha, indexedSha);
            }
            if (StringUtils.hasText(currentEtag) && StringUtils.hasText(indexedEtag)) {
                return Objects.equals(currentEtag, indexedEtag);
            }
            return false;
        } catch (Exception e) {
            log.warn("Fingerprint check failed for post {}: {}", postId, e.getMessage());
            return false;
        }
    }

    /** 按 metadata.postId 精确删除，确保 upsert 幂等 */
    private void deleteExistingChunks(long postId) {
        try {
            if (!StringUtils.hasText(esProps.getIndex())) return;
            es.deleteByQuery(d -> d
                    .index(esProps.getIndex())
                    .query(q -> q.term(t -> t
                            .field("metadata.postId")
                            .value(v -> v.stringValue(String.valueOf(postId))))));
        } catch (Exception e) {
            log.warn("Delete old chunks failed for post {}: {}", postId, e.getMessage());
        }
    }

    private static String asString(Object o) {
        return o == null ? null : String.valueOf(o);
    }

    private String fetchContent(String url) {
        // 带超时 + 指数退避重试的拉取（最多 2 次）。
        // 超时由注入的 ragFetchRestTemplate 控制：connect 3s + read 10s。
        // 之前实现是无超时 + 无重试，CDN 慢会阻塞整条问答。
        Exception last = null;
        long backoffMs = 200;
        for (int attempt = 0; attempt <= FETCH_RETRY_MAX; attempt++) {
            try {
                return http.getForObject(url, String.class);
            } catch (Exception e) {
                last = e;
                log.warn("[RagIndexService] fetchContent attempt={} failed: {}", attempt + 1, e.getMessage());
                if (attempt < FETCH_RETRY_MAX) {
                    try {
                        Thread.sleep(backoffMs);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        break;
                    }
                    backoffMs *= 2;
                }
            }
        }
        log.error("[RagIndexService] fetchContent exhausted retries, url={}, lastError={}",
                url, last == null ? "n/a" : last.getMessage());
        return null;
    }

    /** fetchContent 重试上限（不含首轮：attempt=0,1,2 即首轮+2 次重试，共 3 次）。 */
    private static final int FETCH_RETRY_MAX = 2;

    /**
     * 异步预热入口：用户在 Controller 层（打开文章详情页）调用此方法，
     * 异步触发 ensureIndexed，不阻塞详情页响应。
     *
     * 前提：Spring Boot 启动类需加 @EnableAsync 才会真正异步。
     * 当前项目若未启用 @EnableAsync，本方法退化为同步调用（语义不变，仅阻塞）。
     *
     * 调用方示例（KnowPostController）：
     *   ragIndexService.prewarmAsync(postId);   // 不阻塞主线程
     */
    @Async("ragIndexExecutor")
    public void prewarmAsync(long postId) {
        try {
            int n = reindexSinglePost(postId);
            if (n > 0) {
                log.info("[RagIndexService] prewarm postId={} indexed {} chunks", postId, n);
            }
        } catch (Exception e) {
            log.warn("[RagIndexService] prewarm postId={} failed: {}", postId, e.getMessage());
        }
    }
}
