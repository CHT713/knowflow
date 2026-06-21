package com.cht.llm.rag.graph;

import com.cht.llm.rag.retrieve.RagCandidate;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * GraphRAG 扩展入口（向后兼容壳）。
 *
 * 历史原因：这是项目里原有的 GraphRAG 入口类，被 RagOrchestrator 直接注入。
 * 升级后把行为委托给 GraphAdapter（默认 NoopGraphAdapter，保持原行为）。
 * 老 RagOrchestrator 不需要改代码。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class GraphContextExpander {

    private final GraphAdapter adapter;

    public List<RagCandidate> expand(List<RagCandidate> initial, List<RagCandidate> allInPost) {
        return adapter.expand(initial, allInPost);
    }
}
