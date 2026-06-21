package com.cht.llm.rag.retrieve;

/**
 * InPostFallbackRetriever.allInPost() 失败时抛出的运行时异常。
 *
 * 设计意图（与 VectorRetriever / Bm25Retriever 区分开）：
 *   - Vector / BM25 失败时返回空列表（这些通道的数据汇入 RRF，"真空"和"错误"在 RRF
 *     阶段语义等价，都退化为"该通道无候选"）。
 *   - InPostFallbackRetriever 服务于 SUMMARY / Expand 路径，需要调用方区分
 *     "postId 真没索引（真空）"与"ES 挂了（系统错误）"——
 *     前者走 REFUSE_NO_EVIDENCE，后者需要在 trace 标 ERROR 并让运维感知。
 *     因此这里保留异常信号，由调用方 SummaryEvidenceSelector / ExpandStage catch 后
 *     走 SelectionResult.error(...) 或 trace 标记。
 *
 * 用 IllegalStateException 太宽泛（任何代码都可能抛），不利于调用方精确 catch；
 * 显式类型让契约更清晰，调用方 catch InPostRetrieveException 即可。
 *
 * 主链路不破：所有已知调用方都包了 try/catch 接住；上层 RagOrchestrator 也有兜底 catch。
 */
public class InPostRetrieveException extends RuntimeException {

    public InPostRetrieveException(String message, Throwable cause) {
        super(message, cause);
    }
}
