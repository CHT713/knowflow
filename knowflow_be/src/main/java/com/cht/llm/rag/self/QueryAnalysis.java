package com.cht.llm.rag.self;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.ArrayList;
import java.util.List;

/**
 * Self-RAG 的分析结果：
 *   - intent：查询意图；
 *   - needRetrieval：是否需要先检索（不需要的话直接交给 LLM 答）；
 *   - needImageEvidence：是否需要图片证据；
 *   - needGraphExpand：是否需要 GraphRAG 图扩展；
 *   - rewrittenQuery：用于二次检索的改写后问题（CRAG 的 REWRITE_AND_RETRY 流程会用）。
 *
 * 大模型路径额外会填的字段（规则兜底时这些字段是 null/空）：
 *   - subQuestions：多跳问题拆解后的子问题列表（每一条独立检索）；
 *   - scope：检索范围（"single_post" / "all"），目前 MVP 都是 single_post；
 *   - evidencePreference：证据偏好（"text" / "image" / "table" / "mixed"）；
 *   - confidence：分类置信度 [0, 1]，低于阈值时回退到规则；
 *   - fromLlm：本次结果是否来自大模型（用于 trace 记录）；
 *   - traceEvent：agents.md §16 OUT_OF_SCOPE 误判保护路径事件名，由 Orchestrator 写到 trace 决策日志；
 *     * "out-of-scope:confirmed"            规则硬拒 / LLM 高置信度拒
 *     * "out-of-scope:low-confidence-probe" LLM 抽风标 OOS + confidence 低 → 放行进入证据探测
 *     * "out-of-scope:rescued-by-evidence"  后续 evaluator 找到强证据（由 Orchestrator 在 REFUSE 路径反查后填回）
 *     * null/空                              其他 intent 不需要事件名
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
public class QueryAnalysis {
    private QueryIntent intent = QueryIntent.TEXT_FACT;
    private boolean needRetrieval = true;
    private boolean needImageEvidence = false;
    private boolean needGraphExpand = false;
    private String rewrittenQuery;

    // === 大模型路径扩展字段 ===
    private List<String> subQuestions = new ArrayList<>();
    private String scope = "single_post";
    private String evidencePreference = "text";
    private Double confidence;
    private boolean fromLlm = false;
    /**
     * agents.md §16 OUT_OF_SCOPE 路径事件名。Orchestrator 在 trace 决策日志里读取并写入。
     * 默认 null：非 OUT_OF_SCOPE 或不需要标记。
     */
    private String traceEvent;
}
