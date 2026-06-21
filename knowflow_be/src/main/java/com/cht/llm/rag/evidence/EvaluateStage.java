package com.cht.llm.rag.evidence;

import com.cht.llm.rag.retrieve.RetrievalEvaluator;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

/**
 * 证据链路 Stage 2：综合评估。
 *
 * 职责（只做一件事）：
 *   调 RetrievalEvaluator 综合判断当前 candidates，产出 EvaluateResult。
 *   写到 ctx.lastEval（withEval 会自动 attempt++）。
 *
 * 不做的事：
 *   - 不做召回（由 InitialRetrievalStage / RewriteStage 负责）
 *   - 不做扩展（由 ExpandStage 负责）
 *   - 不做状态转移（由 StateMachine 决定下一步）
 *
 * 注意：
 *   这个 Stage 响应 EVAL_PENDING（等待评估）。
 *   每次评估后 ctx.attempt 自动 +1，所以 attempt 字段记录是第几轮评估。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class EvaluateStage implements EvidenceStage {

    private final RetrievalEvaluator evaluator;

    @Override
    public EvidenceState appliesTo() {
        return EvidenceState.EVAL_PENDING;
    }

    /**
     * 评估当前 ctx.candidates，写入 ctx.lastEval（自动 attempt++）。
     */
    @Override
    public EvidenceContext process(EvidenceContext ctx) {
        RetrievalEvaluator.EvaluateResult eval = evaluator.evaluate(ctx.candidates(), ctx.question(), ctx.analysis());
        ctx = ctx.appendTrace(String.format("evaluate:attempt=%d decision=%s conf=%.2f",
                ctx.attempt(), eval.decision(), eval.confidence()));
        return ctx.withEval(eval);
    }
}
