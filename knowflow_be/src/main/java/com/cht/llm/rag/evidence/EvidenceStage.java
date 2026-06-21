package com.cht.llm.rag.evidence;

/**
 * 证据链路阶段（Stage）：每个 Stage 只负责一个状态的处理。
 *
 * 设计原则（关键）：
 *   1. 每个 Stage 只做一件事：处理 ctx，返回新 ctx
 *   2. Stage 不知道状态机存在——不做状态转移决策
 *   3. 状态转移由 EvidenceStateMachine 统一管理（纯函数）
 *   4. Pipeline 编排：while循环 + 查 stageMap + 状态机算下一状态
 *
 * 链路清晰 vs 之前 switch+if 大泥球：
 *   - 加新阶段（比如未来接 Rerank）只需新增一个 Stage，Pipeline 不动
 *   - 改转移规则只改 StateMachine，Stages 不动
 *   - 每个 Stage 可独立单元测试
 */
public interface EvidenceStage {

    /**
     * 这个 Stage 响应什么状态。
     * Pipeline 只在 ctx 当前状态 == appliesTo() 时才调用本 stage。
     */
    EvidenceState appliesTo();

    /**
     * 处理 ctx，返回新的 ctx（immutable，不可变）。
     * 注意：本方法不修改 ctx，不做状态转移，只做事。
     */
    EvidenceContext process(EvidenceContext ctx);
}
