package com.cht.llm.rag.evidence;

import com.cht.llm.rag.graph.GraphContextExpander;
import com.cht.llm.rag.retrieve.InPostFallbackRetriever;
import com.cht.llm.rag.retrieve.InPostRetrieveException;
import com.cht.llm.rag.retrieve.RagCandidate;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * 证据链路 Stage 4：上下文扩展（仅一次，状态机硬控制不循环）。
 *
 * 职责（只做一件事）：
 *   当 StateMachine 把状态转移到 EXPANDED 时被调用，
 *   用 GraphContextExpander 扩展 candidates（同小节 / 邻接 chunk）。
 *
 * 实现细节（防"越扩越脏"）：
 *   1. 拉同 postId 所有 chunk
 *   2. NoopGraphAdapter 只扩 prev/next + 同 heading，最多补 6 个
 *   3. 扩展后按 position 排序，给 LLM 看文章原顺序
 *
 * 不循环保证：
 *   StateMachine 在 EVALUATED (attempt>=1) 时把 EXPAND_CONTEXT 降级为 ACCEPTED，
 *   所以这个 Stage 最多被调用一次。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class ExpandStage implements EvidenceStage {

    private final InPostFallbackRetriever inPostFallbackRetriever;
    private final GraphContextExpander graphExpander;

    @Override
    public EvidenceState appliesTo() {
        return EvidenceState.EXPAND_PENDING;
    }

    @Override
    public EvidenceContext process(EvidenceContext ctx) {
        List<RagCandidate> allInPost;
        try {
            allInPost = inPostFallbackRetriever.allInPost(ctx.postId());
        } catch (InPostRetrieveException e) {
            log.warn("[ExpandStage] allInPost failed for postId={}, keep original candidates: {}",
                    ctx.postId(), e.getMessage());
            return ctx.appendTrace("expand:all-in-post-error: " + e.getClass().getSimpleName());
        }
        List<RagCandidate> expanded = graphExpander.expand(ctx.candidates(), allInPost);
        int expandedSize = expanded == null ? 0 : expanded.size();
        ctx = ctx.appendTrace("expand:before=" + ctx.candidates().size() + " after=" + expandedSize);
        return ctx.withCandidates(expanded == null ? List.of() : expanded);
    }
}
