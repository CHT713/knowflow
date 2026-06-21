package com.cht.llm.rag.rerank;

import com.cht.llm.rag.config.RagProperties;
import com.cht.llm.rag.retrieve.RagCandidate;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * Rerank 路由器（规划）。
 *
 * 当前真实情况：项目里没有真正 rerank，rag.rerank.mode 默认 noop。
 *              整个 rag.rerank.enabled 默认 false，所以 RagOrchestrator 不会调用 rerank。
 *
 * 升级规划：RagOrchestrator 在 RRF 之后调用 dispatcher.rerank(...)；
 *          dispatcher 根据 rag.rerank.mode 选 Noop / Http / LlmJudge。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class RerankerDispatcher {

    private final RagProperties props;
    private final NoopReranker noop;
    private final HttpReranker http;
    private final LlmJudgeReranker llmJudge;

    public List<RagCandidate> rerank(String question, List<RagCandidate> candidates) {
        if (!props.getRerank().isEnabled()) return candidates;
        String mode = props.getRerank().getMode() == null ? "noop" : props.getRerank().getMode().toLowerCase();
        return switch (mode) {
            case "http" -> http.rerank(question, candidates);
            case "llm-judge" -> llmJudge.rerank(question, candidates);
            default -> noop.rerank(question, candidates);
        };
    }
}
