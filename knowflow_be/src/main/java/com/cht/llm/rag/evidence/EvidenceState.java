package com.cht.llm.rag.evidence;

/**
 * 证据链路状态机：定义所有可能的状态。
 *
 * 状态语义（命名严格区分"等待做什么"）：
 *   - INIT           初始，等待 InitialRetrievalStage 跑
 *   - EVAL_PENDING   等待 EvaluateStage 跑（candidates 已就绪）
 *   - REWRITE_PENDING 等待 RewriteStage 跑（评估决定要改写）
 *   - EXPAND_PENDING  等待 ExpandStage 跑（评估决定要扩展）
 *   - ACCEPTED       终态：证据足够，进入生成
 *   - REFUSED        终态：拒答
 *
 * 状态转移（由 EvidenceStateMachine 决定）：
 * <pre>
 *   INIT
 *     │  InitialRetrievalStage 完成
 *     ▼
 *   EVAL_PENDING
 *     │
 *     ├── attempt==0 + decision=ACCEPT          → ACCEPTED
 *     ├── attempt==0 + decision=EXPAND_CONTEXT  → EXPAND_PENDING
 *     ├── attempt==0 + decision=REWRITE_AND_RETRY → REWRITE_PENDING
 *     ├── attempt==0 + decision=REFUSE          → REFUSED
 *     │                                            （attempt>=1 时）
 *     ├── attempt>=1 + decision=ACCEPT/EXPAND   → ACCEPTED（尽力答）
 *     └── attempt>=1 + decision=REFUSE/RETRY    → REFUSED（不循环）
 *
 *   REWRITE_PENDING
 *     │  RewriteStage 完成
 *     ▼
 *   EVAL_PENDING
 *
 *   EXPAND_PENDING
 *     │  ExpandStage 完成
 *     ▼
 *   EVAL_PENDING
 * </pre>
 *
 * 防循环硬规则：
 *   EVAL_PENDING 在 attempt>=1 时不再回到 REWRITE_PENDING/EXPAND_PENDING，
 *   由 StateMachine 在 afterEvaluated() 中硬控制。
 */
public enum EvidenceState {
    INIT,                // 初始，等待初次召回
    EVAL_PENDING,        // 等待评估
    REWRITE_PENDING,     // 等待改写重检索
    EXPAND_PENDING,      // 等待上下文扩展
    ACCEPTED,            // 终态
    REFUSED              // 终态
}
