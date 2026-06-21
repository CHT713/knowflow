package com.cht.llm.rag.evidence;

import com.cht.llm.rag.retrieve.RagEvidenceResult;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 证据链路 Pipeline 编排器。
 *
 * 职责（极简，只编排）：
 *   1. 初始化 EvidenceContext
 *   2. 循环：查 stageMap 拿当前状态对应的 stage → 跑 stage → 调 StateMachine 算下一态
 *   3. 到达终态（ACCEPTED / REFUSED）退出
 *
 * 设计原则：
 *   - 不做召回 / 评估 / 改写 / 扩展的业务逻辑（都在 Stage 里）
 *   - 不做状态转移的决策（在 StateMachine 里）
 *   - 只做编排：while 循环 + 状态查询
 *
 * 链路清晰 vs RagEvidenceWorkflow 大泥球：
 *   - 加新阶段（如未来 Rerank 独立 stage）只需注册到 stageMap，编排代码不动
 *   - 改转移规则只改 StateMachine，Stages / Pipeline 都不动
 *   - 每个 Stage 可独立单元测试
 *
 * 防意外循环：硬上限 MAX_STEPS=10（实际最多 5-6 步），防止 Stage 互相 transfer 时卡死。
 */
@Slf4j
@Component
public class EvidencePipeline {

    /** 硬上限：防止 stage 实现 bug 互相 transfer 死循环 */
    private static final int MAX_STEPS = 10;

    private final Map<EvidenceState, EvidenceStage> stageMap;
    private final EvidenceStateMachine stateMachine;

    public EvidencePipeline(List<EvidenceStage> stages, EvidenceStateMachine stateMachine) {
        this.stateMachine = stateMachine;
        this.stageMap = new HashMap<>();
        // Spring 自动注入所有 EvidenceStage，按 appliesTo() 注册到 map
        for (EvidenceStage stage : stages) {
            EvidenceStage prev = stageMap.put(stage.appliesTo(), stage);
            if (prev != null) {
                throw new IllegalStateException("duplicate stage for state " + stage.appliesTo()
                        + ": " + prev.getClass().getSimpleName() + " vs " + stage.getClass().getSimpleName());
            }
        }
        log.info("[EvidencePipeline] registered stages: {}", stageMap.keySet());
    }

    /**
     * 跑完整证据链路，返回 RagEvidenceResult。
     */
    public RagEvidenceResult run(EvidenceContext ctx) {
        EvidenceState current = EvidenceState.INIT;

        for (int step = 0; step < MAX_STEPS; step++) {
            if (stateMachine.isTerminal(current)) {
                break;
            }
            EvidenceStage stage = stageMap.get(current);
            if (stage == null) {
                // 没有响应 current 的 stage（不应该发生）→ 兜底拒答
                log.warn("[EvidencePipeline] no stage for state {}, refuse", current);
                ctx = ctx.appendTrace("no-stage-for:" + current);
                current = EvidenceState.REFUSED;
                break;
            }
            // 跑 stage
            ctx = stage.process(ctx);
            // 算下一态（纯函数）
            current = stateMachine.nextState(current, ctx);
        }

        // 兜底：达到 MAX_STEPS 仍未到终态，强制 REFUSED
        if (!stateMachine.isTerminal(current)) {
            log.warn("[EvidencePipeline] hit MAX_STEPS without terminal state, force refuse");
            ctx = ctx.appendTrace("hit-max-steps:" + MAX_STEPS);
            current = EvidenceState.REFUSED;
        }

        ctx = ctx.appendTrace("final:" + current.name());
        // 用 state machine 的 final state 作为 decision（不是 lastEval.decision）：
        // state machine 可能把 EXPAND_CONTEXT 降级为 ACCEPTED，但 ctx.lastEval 仍是 EXPAND_CONTEXT，
        // 必须用 final state 才能反映真实决策。
        return ctx.toResult(current);
    }
}
