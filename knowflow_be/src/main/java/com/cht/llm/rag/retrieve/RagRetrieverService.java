package com.cht.llm.rag.retrieve;

import com.cht.llm.rag.config.RagProperties;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * RAG 检索编排：把 vector / bm25 / 后续 graph 拼接起来。
 * 这一层是 CRAG 的入口，RetrievalEvaluator 在这里做判断。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class RagRetrieverService {

    private final VectorRetriever vectorRetriever;
    private final Bm25Retriever bm25Retriever;
    private final HybridFusion fusion;
    private final RagProperties props;

    public List<RagCandidate> retrieve(long postId, String query) {
        return retrieve(postId, query, -1);
    }

    /**
     * 召回 + 融合，返回 finalTopK 个候选。
     * 该方法不做决策，只负责"先召回到这些 chunk"；决策由调用方用 RetrievalEvaluator 判断。
     *
     * @param topK 请求级覆盖；<=0 时走 RagProperties 默认值
     */
    public List<RagCandidate> retrieve(long postId, String query, int topK) {
        return retrieve(postId, query, topK, Set.of("vector", "bm25"));
    }

    public List<RagCandidate> retrieve(long postId, String query, int topK, Set<String> allowedChannels) {
        List<List<RagCandidate>> channels = new ArrayList<>();
        int vK = topK > 0 ? topK : props.getRetrieval().getVectorTopK();
        int bK = topK > 0 ? topK : props.getRetrieval().getBm25TopK();
        Set<String> allowed = normalizeChannels(allowedChannels);
        if (allowed.contains("vector")) {
            try {
                channels.add(vectorRetriever.retrieve(postId, query, vK));
            } catch (Exception e) {
                log.warn("vector retrieve failed: {}", e.getMessage());
            }
        }
        if (props.getRetrieval().isEnableBm25() && allowed.contains("bm25")) {
            try {
                channels.add(bm25Retriever.retrieve(postId, query, bK));
            } catch (Exception e) {
                log.warn("bm25 retrieve failed: {}", e.getMessage());
            }
        }
        return fusion.fuse(channels);
    }

    private static Set<String> normalizeChannels(Set<String> channels) {
        if (channels == null || channels.isEmpty()) {
            return Set.of("vector", "bm25");
        }
        return channels.stream()
                .filter(java.util.Objects::nonNull)
                .map(s -> s.toLowerCase(Locale.ROOT))
                .collect(Collectors.toSet());
    }
}
