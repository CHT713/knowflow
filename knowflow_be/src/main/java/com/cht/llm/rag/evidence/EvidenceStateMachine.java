package com.cht.llm.rag.evidence;

import com.cht.llm.rag.retrieve.RetrievalDecision;
import com.cht.llm.rag.retrieve.RetrievalEvaluator;
import org.springframework.stereotype.Component;

/**
 * 证据链路状态机：纯函数，根据当前状态 + 评估结果 算下一状态。
 *
 * ============================================================
 * 关键设计（防循环硬控制）：
 *   "rewrite/expand 不循环" 由 attempt 字段硬控制：
 *     - attempt == 0：初次评估，4 种 decision 都可能（ACCEPT/EXPAND/RETRY/REFUSE）
 *     - attempt >= 1：重试/扩展后评估，REWRITE_AND_RETRY 直接 REFUSED，EXPAND_CONTEXT 降级 ACCEPTED
 *
 * 好处：
 *   - Stage 完全不感知"是不是循环了"
 *   - 状态机用 attempt 一个变量就能硬控制所有规则
 *   - 易测试：纯函数，无副作用
 * ============================================================
 */
@Component
public class EvidenceStateMachine {

    /**
     * 计算下一状态（纯函数）。
     *
     * @param current 当前状态
     * @param ctx 当前上下文
     * @return 下一状态（可能是 ACCEPTED / REFUSED 终态）
     */
    public EvidenceState nextState(EvidenceState current, EvidenceContext ctx) {
        return switch (current) {
            // 初次召回完成后，下一步必然是评估
            case INIT -> EvidenceState.EVAL_PENDING;
            // 改写重检索 / 上下文扩展完成后，下一步必然是再评估
            case REWRITE_PENDING -> EvidenceState.EVAL_PENDING;
            case EXPAND_PENDING -> EvidenceState.EVAL_PENDING;
            // 评估完成后，根据 decision + attempt 算下一态
            case EVAL_PENDING -> afterEvaluated(ctx);
            // 终态不变
            case ACCEPTED, REFUSED -> current;
        };
    }

    /**
     * 评估完成后，根据 decision 和 attempt 决定下一步。
     *
     * 关键规则：
     *   - attempt==1（刚评估完 1 次，还没 retry/expand）：4 种 decision 都可能
     *   - attempt>=2（已 retry/expand 过 1 次）：
     *       REWRITE_AND_RETRY → REFUSED（不循环）
     *       EXPAND_CONTEXT    → ACCEPTED（尽力答，不再扩）
     *       ACCEPT           → ACCEPTED
     *       REFUSE           → REFUSED
     *
     * attempt 语义说明：
     *   - EvidenceContext.init() 返回 attempt=0（未评估）
     *   - EvaluateStage.process() 调 ctx.withEval(eval)，内部 attempt+1
     *   - 所以在 EVAL_PENDING 状态下 ctx.attempt() == 1 表示"已评估 1 次"
     */
    private EvidenceState afterEvaluated(EvidenceContext ctx) {
        RetrievalEvaluator.EvaluateResult eval = ctx.lastEval();
        if (eval == null) {
            return EvidenceState.REFUSED;
        }
        RetrievalDecision d = eval.decision();
        boolean isFirstAttempt = (ctx.attempt() == 1);

        return switch (d) {
            case ACCEPT -> EvidenceState.ACCEPTED;
            case EXPAND_CONTEXT -> isFirstAttempt ? EvidenceState.EXPAND_PENDING : EvidenceState.ACCEPTED;
            case REWRITE_AND_RETRY -> isFirstAttempt ? EvidenceState.REWRITE_PENDING : EvidenceState.REFUSED;
            case REFUSE -> EvidenceState.REFUSED;
        };
    }

    public boolean isTerminal(EvidenceState state) {
        return state == EvidenceState.ACCEPTED || state == EvidenceState.REFUSED;
    }
}
