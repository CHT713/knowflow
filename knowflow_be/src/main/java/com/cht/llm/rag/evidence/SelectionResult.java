package com.cht.llm.rag.evidence;

/**
 * EvidenceSelector 统一返回结果：candidates + 可选 trace 步骤 + 可选 error 信息。
 *
 * 为什么需要这个 record（而不是裸 List<RagCandidate>）：
 *   agents.md §11 要求"日志 trace 能区分 SUMMARY 同篇覆盖失败 vs ES 异常"。
 *   如果 selector 只返 List，调用方无法区分：
 *     - "postId 真没索引 chunk"（空列表，正常拒答）
 *     - "ES 挂了 / 网络异常"（也是空列表，但运维需要知道）
 *   通过 SelectionResult.errorMessage 显式携带错误状态，调用方决定 trace / REFUSE 路径。
 */
public record SelectionResult(
        java.util.List<com.cht.llm.rag.retrieve.RagCandidate> candidates,
        String errorMessage  // null 表示成功（包括"空"也是成功）；非 null 表示 selector 内部失败
) {
    public boolean isError() {
        return errorMessage != null;
    }

    public boolean isEmpty() {
        return candidates == null || candidates.isEmpty();
    }

    public static SelectionResult ok(java.util.List<com.cht.llm.rag.retrieve.RagCandidate> candidates) {
        return new SelectionResult(candidates, null);
    }

    public static SelectionResult error(String message) {
        return new SelectionResult(java.util.List.of(), message);
    }
}