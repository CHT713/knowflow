package com.cht.llm.rag.evidence;

import com.cht.llm.rag.config.RagProperties;
import com.cht.llm.rag.retrieve.RagCandidate;
import com.cht.llm.rag.self.QueryAnalysis;
import com.cht.llm.rag.self.QueryIntent;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * 证据链路 Stage 1：初次召回。
 *
 * 职责（v3，按 agents.md §7 抽象边界 + 原则 3 — 路由而非堆 if-else）：
 *   - 只做"按 intent 路由到不同 EvidenceSelector"。
 *   - 不再直接持有 RagRetrieverService / MultiVariantRetriever / RerankerDispatcher /
 *     QueryRewriteService 等检索细节依赖（这些封进 FactEvidenceSelector）。
 *
 *   路由规则：
 *     - SUMMARY / GRAPH_GLOBAL → SummaryEvidenceSelector（同篇全文覆盖）
 *     - TEXT_FACT / CHAT / IMAGE → FactEvidenceSelector（RRF + rewrite + rerank）
 *     - 默认（intent 缺失）→ FactEvidenceSelector
 *
 * 不做的事：
 *   - 不做评估（评估由 EvaluateStage 负责）
 *   - 不做扩展 / 重写（由 Selector 负责）
 *   - 不做证据选择的具体策略（封进 Selector）
 *   - 不做状态转移（由 StateMachine 负责）
 *
 * 输出：ctx.candidates 被填充，trace 增加 step 记录
 *   - "summary:in-post-empty"   postId 无索引 chunk，pipeline 进入 REFUSE
 *   - "summary:in-post-coverage count=N"  SUMMARY 命中同篇全文
 *   - "initial:retrieve(rewrite=N variants)" rewrite 多路召回
 *   - "initial:retrieve(rrf)"   单路 RRF 召回
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class InitialRetrievalStage implements EvidenceStage {

    private final FactEvidenceSelector factEvidenceSelector;
    private final SummaryEvidenceSelector summaryEvidenceSelector;
    private final RagProperties props;

    @Override
    public EvidenceState appliesTo() {
        return EvidenceState.INIT;
    }

    @Override
    public EvidenceContext process(EvidenceContext ctx) {
        QueryAnalysis analysis = ctx.analysis();
        QueryIntent intent = analysis != null && analysis.getIntent() != null
                ? analysis.getIntent()
                : QueryIntent.TEXT_FACT;

        // SUMMARY / GRAPH_GLOBAL：同篇全文覆盖（agents.md §1）
        if (intent == QueryIntent.SUMMARY || intent == QueryIntent.GRAPH_GLOBAL) {
            return processSummaryIntent(ctx);
        }

        // TEXT_FACT / CHAT / IMAGE：事实问答证据策略（agents.md §7 + §11）
        return processFactIntent(ctx, intent);
    }

    /**
     * SUMMARY 类问题：委托 SummaryEvidenceSelector 选同篇全文覆盖证据。
     * trace 标识由 Stage 统一追加（trace 是 evidence pipeline 的执行路径，不是 Selector 内部细节）。
     *
     * 区分"空"vs"错误"（agents.md §11）：
     *   - 空：postId 真没索引 chunk → trace "summary:in-post-empty"，pipeline REFUSE
     *   - 错误：ES 挂了 / 网络异常 → trace "summary:in-post-error: <msg>"，pipeline REFUSE，
     *           但运维能一眼区分是 ES 出问题还是数据缺失
     */
    private EvidenceContext processSummaryIntent(EvidenceContext ctx) {
        SelectionResult result = summaryEvidenceSelector.select(
                ctx.postId(), props.getInPost().getMaxPerPost());
        if (result.isError()) {
            return ctx.appendTrace("summary:in-post-error: " + result.errorMessage())
                    .withCandidates(List.of());
        }
        List<RagCandidate> selected = result.candidates();
        if (selected == null || selected.isEmpty()) {
            return ctx.appendTrace("summary:in-post-empty")
                    .withCandidates(List.of());
        }
        return ctx.appendTrace("summary:in-post-coverage count=" + selected.size())
                .withCandidates(selected);
    }

    /**
     * 事实问答类问题：委托 FactEvidenceSelector 走 RRF + 可选 rewrite + rerank。
     * trace 文案按 rag.rewrite.enabled 区分（agents.md §11 hybrid 策略）。
     */
    private EvidenceContext processFactIntent(EvidenceContext ctx, QueryIntent intent) {
        String query = ctx.analysis() != null && ctx.analysis().getRewrittenQuery() != null
                && !ctx.analysis().getRewrittenQuery().isBlank()
                ? ctx.analysis().getRewrittenQuery()
                : ctx.question();

        List<RagCandidate> candidates = factEvidenceSelector.select(
                ctx.postId(), query, intent, ctx.topK());

        String traceTag;
        if (candidates == null || candidates.isEmpty()) {
            traceTag = "initial:no-candidates";
        } else if (props.getRewrite().isEnabled()) {
            // rewrite 开启：trace 不暴露具体变体数（Selector 内部细节），只标记路径
            traceTag = "initial:retrieve(rewrite=multi-variant)";
        } else {
            traceTag = "initial:retrieve(rrf)";
        }
        return ctx.appendTrace(traceTag)
                .withCandidates(candidates == null ? List.of() : candidates);
    }
}