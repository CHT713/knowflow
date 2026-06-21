package com.cht.llm.rag.retrieve;

import com.cht.llm.rag.evidence.EvidenceContext;
import com.cht.llm.rag.evidence.EvidencePipeline;
import com.cht.llm.rag.self.QueryAnalysis;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

/**
 * RAG 证据链路公开入口（thin wrapper）。
 *
 * ============================================================
 * 改造（v3，按用户方案 "Pipeline + 状态机"）：
 *   把实际编排逻辑全部委托给 EvidencePipeline + EvidenceStateMachine + 4 个 Stage。
 *   本类只做"入口适配"——把 RagOrchestrator 的调用形式转换成 EvidencePipeline 需要的 EvidenceContext。
 *
 * 链路（每条最多走 1 次，由 StateMachine 硬控制）：
 *   1) InitialRetrievalStage   ：初次召回（接通 rag.rewrite.enabled）
 *   2) EvaluateStage           ：综合评估
 *   3) RewriteStage  (optional) ：字符串清洗 / LLM 改写重检索
 *   4) ExpandStage   (optional) ：上下文扩展（轻量）
 *   5) Terminal                ：ACCEPTED 返回 evidence / REFUSED 拒答
 * ============================================================
 *
 * 好处：
 *   - 本类只剩 1 个方法 + 1 行委托，无任何业务逻辑
 *   - 所有证据链路逻辑都在 evidence 子包，按职责拆分
 *   - 加新阶段只需新增 Stage @Component 即可，Pipeline 自动注册
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class RagEvidenceWorkflow {

    private final EvidencePipeline evidencePipeline;

    /**
     * 公开入口：跑完整证据链路。
     */
    public RagEvidenceResult run(long postId, String question, QueryAnalysis analysis, int topK) {
        EvidenceContext ctx = EvidenceContext.init(postId, question, analysis, topK);
        return evidencePipeline.run(ctx);
    }
}
