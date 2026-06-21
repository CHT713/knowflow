package com.cht.llm.rag.rewrite;

import java.util.List;

/**
 * Query Rewrite 抽象。所有实现都是"输入原问题 → 输出多个变体 + 通道标记"。
 * 注意：当前项目里只有 NoneRewrite 是真实可用的；其它三个是规划占位实现。
 */
public interface Rewriter {
    /**
     * 期望至少返回原问题本身（保底），变体数量由实现决定。
     * 失败 / 超时 / 解析错误 → 抛异常，由 QueryRewriteService 统一回退。
     */
    List<RewriteVariant> expand(String question);
}
