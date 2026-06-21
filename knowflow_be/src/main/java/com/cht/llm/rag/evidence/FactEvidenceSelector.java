package com.cht.llm.rag.evidence;

import com.cht.llm.rag.config.RagProperties;
import com.cht.llm.rag.rerank.RerankerDispatcher;
import com.cht.llm.rag.retrieve.MultiVariantRetriever;
import com.cht.llm.rag.retrieve.RagCandidate;
import com.cht.llm.rag.retrieve.RagRetrieverService;
import com.cht.llm.rag.rewrite.QueryRewriteService;
import com.cht.llm.rag.rewrite.RewriteVariant;
import com.cht.llm.rag.self.QueryIntent;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * TEXT_FACT / CHAT / IMAGE 类问题的证据选择器。
 *
 * ============================================================
 * 为什么单独抽出来（agents.md §7 抽象边界 + 原则 3 — 不堆 if-else）：
 *   InitialRetrievalStage 不应直接持有 RagRetrieverService / MultiVariantRetriever /
 *   RerankerDispatcher / QueryRewriteService 等多个检索细节依赖。
 *   这些都属于"事实问答的证据策略"，应封进 FactEvidenceSelector。
 *
 *   这样 Stage 只决定"用哪类证据策略"（路由），Selector 才决定"怎么选证据"（细节）：
 *     - SummaryEvidenceSelector  : SUMMARY / GRAPH_GLOBAL 同篇全文覆盖
 *     - FactEvidenceSelector     : TEXT_FACT / CHAT / IMAGE 的 RRF + rewrite + rerank
 *     - 后续可加 ImageEvidenceSelector 等
 *
 * 输入/输出契约：
 *   - 输入：postId + query（rewritten or original）+ intent + topK
 *   - 输出：List<RagCandidate>（可能为空，由调用方决定 trace / REFUSE）
 *   - 不做评估（评估由 EvaluateStage 负责）
 *   - 不调 LLM（不绕过 evidence）
 *   - 不写 trace（trace 由 InitialRetrievalStage 统一追加）
 *
 * 行为：
 *   1) rewrite.enabled = true  → 调 MultiVariantRetriever 多路改写融合召回
 *   2) rewrite.enabled = false → 调 RagRetrieverService 单路（vector + BM25 + RRF）
 *   3) rerank.enabled  = true  → 调 RerankerDispatcher 重排（失败 fallback）
 *
 * 不做的事（明确边界）：
 *   - 不看 question 文本做硬编码（如"AOP"、"这篇文章在说什么"）
 *   - 不做意图分类（intent 由上游 RagQueryAnalyzer 给出）
 *   - 不评估证据质量（评估由 RetrievalEvaluator 负责）
 * ============================================================
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class FactEvidenceSelector {

    private final RagRetrieverService retrieverService;
    private final QueryRewriteService rewriteService;
    private final MultiVariantRetriever multiVariantRetriever;
    private final RerankerDispatcher reranker;
    private final RagProperties props;

    /**
     * 选 fact 类证据。
     *
     * @param postId 文章 id
     * @param query 已 rewritten 或原 question
     * @param intent 主问题意图（决定要不要 graph 通道等；通常 TEXT_FACT / CHAT / IMAGE）
     * @param topK  topK；<=0 时走 RagProperties 默认 finalTopK
     * @return 候选列表；查不到时返回空列表
     */
    public List<RagCandidate> select(long postId, String query, QueryIntent intent, int topK) {
        if (query == null || query.isBlank()) {
            return List.of();
        }

        // 1) 召回（按 rag.rewrite.enabled 选多路 / 单路）
        List<RagCandidate> candidates;
        if (props.getRewrite().isEnabled()) {
            List<RewriteVariant> variants = rewriteService.expand(query);
            candidates = multiVariantRetriever.retrieve(postId, variants, intent, topK);
        } else {
            candidates = retrieverService.retrieve(postId, query, topK);
        }
        if (candidates == null || candidates.isEmpty()) {
            return List.of();
        }

        // 2) rerank（可选，失败 / 返回 null 都 fallback 原候选）
        try {
            List<RagCandidate> reranked = reranker.rerank(query, candidates);
            if (reranked != null) candidates = reranked;
            else log.warn("[FactEvidenceSelector] reranker returned null, fallback to original");
        } catch (Exception e) {
            log.warn("[FactEvidenceSelector] rerank failed, fallback to original: {}", e.getMessage());
        }
        return candidates;
    }
}