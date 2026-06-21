package com.cht.llm.rag.rerank;

import com.cht.llm.rag.retrieve.RagCandidate;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * 当前真实实现：NoopReranker。
 *
 * 不做任何重排，原样返回。
 * 项目当前走的就是这条路：HybridFusion 做完 RRF，Reranker 是 noop，
 * 所以从面试角度说"还没真正接 rerank"是诚实的。
 */
@Component
public class NoopReranker implements Reranker {
    @Override
    public List<RagCandidate> rerank(String question, List<RagCandidate> candidates) {
        return candidates == null ? List.of() : candidates;
    }
}
