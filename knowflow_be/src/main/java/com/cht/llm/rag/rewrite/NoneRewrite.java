package com.cht.llm.rag.rewrite;

import org.springframework.stereotype.Component;

import java.util.List;

/**
 * 当前真实实现：什么都不做，只返回原问题。
 *
 * 这是把 RagQueryAnalyzer.rewriteAndRetrieve() 的"字符串清洗"逻辑下放到 rewrite 层。
 * RagQueryAnalyzer 仍然保留口语词清洗（兼容老调用方），这里只负责"生成多路 query"这件事。
 */
@Component
public class NoneRewrite implements Rewriter {
    @Override
    public List<RewriteVariant> expand(String question) {
        return List.of(RewriteVariant.original(question));
    }
}
