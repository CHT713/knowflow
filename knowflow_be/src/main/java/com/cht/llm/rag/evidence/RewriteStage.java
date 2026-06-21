package com.cht.llm.rag.evidence;

import com.cht.llm.rag.config.RagProperties;
import com.cht.llm.rag.rerank.RerankerDispatcher;
import com.cht.llm.rag.retrieve.RagCandidate;
import com.cht.llm.rag.self.RagQueryAnalyzer;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * 证据链路 Stage 3：改写重检索（仅一次，状态机硬控制不循环）。
 *
 * 职责（只做一件事）：
 *   当 StateMachine 把状态转移到 REWRITE_RETRIEVED 时被调用，
 *   用改写后的 query 重新检索，产出新的 candidates。
 *
 * 改写方式：
 *   - rag.rewrite.enabled=true：用 rewriteService.expand + multiVariantRetriever（LLM 改写）
 *   - 默认：用 queryAnalyzer.rewriteAndRetrieve（字符串清洗）
 *
 * 不循环保证：
 *   StateMachine 在 EVALUATED (attempt>=1) 时把 REWRITE_AND_RETRY 直接转 REFUSED，
 *   所以这个 Stage 最多被调用一次（attempt 只能从 0 升到 1）。
 *
 * 不做的事：
 *   - 不做评估（由 EvaluateStage 负责）
 *   - 不做扩展（由 ExpandStage 负责）
 *   - 不做状态转移
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class RewriteStage implements EvidenceStage {

    private final RagQueryAnalyzer queryAnalyzer;
    private final RerankerDispatcher reranker;
    private final com.cht.llm.rag.rewrite.QueryRewriteService rewriteService;
    private final com.cht.llm.rag.retrieve.MultiVariantRetriever multiVariantRetriever;
    private final RagProperties props;

    @Override
    public EvidenceState appliesTo() {
        return EvidenceState.REWRITE_PENDING;
    }

    @Override
    public EvidenceContext process(EvidenceContext ctx) {
        List<RagCandidate> candidates;
        if (props.getRewrite().isEnabled()) {
            // LLM rewrite 多路变体重检索
            List<com.cht.llm.rag.rewrite.RewriteVariant> variants = rewriteService.expand(ctx.question());
            candidates = multiVariantRetriever.retrieve(
                    ctx.postId(), variants, ctx.analysis().getIntent(), ctx.topK());
            ctx = ctx.appendTrace("rewrite:retrieve(llm-variants=" + variants.size() + ")");
        } else {
            // 默认：字符串清洗改写
            candidates = queryAnalyzer.rewriteAndRetrieve(ctx.postId(), ctx.question(), ctx.topK());
            ctx = ctx.appendTrace("rewrite:retrieve(string-clean)");
        }

        // rerank（可选）
        if (candidates != null && !candidates.isEmpty() && props.getRerank().isEnabled()) {
            try {
                candidates = reranker.rerank(ctx.question(), candidates);
                ctx = ctx.appendTrace("rewrite:rerank");
            } catch (Exception e) {
                log.warn("[RewriteStage] rerank failed, fallback: {}", e.getMessage());
            }
        }

        if (candidates == null || candidates.isEmpty()) {
            ctx = ctx.appendTrace("rewrite:no-candidates");
        }

        return ctx.withCandidates(candidates == null ? List.of() : candidates);
    }
}
