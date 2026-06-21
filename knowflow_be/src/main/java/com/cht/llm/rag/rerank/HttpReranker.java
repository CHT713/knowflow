package com.cht.llm.rag.rerank;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.cht.llm.rag.config.RagProperties;
import com.cht.llm.rag.retrieve.RagCandidate;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;

/**
 * HTTP 模式 Reranker：调外部 cross-encoder 服务（BGE-reranker / Cohere Rerank / Jina reranker）。
 *
 * 这是规划实现：当前项目里 rag.rerank.mode 默认 noop，这个类不会被调用。
 *
 * 协议：把 (query, chunk_text) 列表 POST 到 endpoint，
 *      期望响应形如 {"results":[{"index":0,"score":0.91},{"index":3,"score":0.74}, ...]}
 *      —— 这是 BGE-reranker / Cohere Rerank / Jina reranker 的通用格式。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class HttpReranker implements Reranker {

    private final RagProperties props;

    @Override
    public List<RagCandidate> rerank(String question, List<RagCandidate> candidates) {
        if (candidates == null || candidates.isEmpty()) return candidates;
        RagProperties.Rerank cfg = props.getRerank();
        if (!cfg.isEnabled() || cfg.getHttpEndpoint() == null || cfg.getHttpEndpoint().isBlank()) {
            log.warn("[HttpReranker] rerank disabled or endpoint empty, fallback to noop");
            return candidates;
        }
        int timeoutMs = cfg.getTimeoutMs() > 0 ? cfg.getTimeoutMs() : 6000;
        try {
            // 构造请求体
            List<Map<String, Object>> docs = new ArrayList<>();
            List<String> texts = new ArrayList<>();
            for (RagCandidate c : candidates) {
                texts.add(c.text() == null ? "" : c.text());
            }
            Map<String, Object> body = new HashMap<>();
            body.put("query", question);
            body.put("documents", texts);
            if (!cfg.getHttpModel().isBlank()) body.put("model", cfg.getHttpModel());

            RestClient rc = RestClient.builder()
                    .baseUrl(cfg.getHttpEndpoint())
                    .build();
            String resp = rc.post()
                    .header("Content-Type", "application/json")
                    .header("Authorization", cfg.getHttpApiKey() == null ? "" : "Bearer " + cfg.getHttpApiKey())
                    .body(body)
                    .retrieve()
                    .body(String.class);
            return parseAndRerank(resp, candidates, timeoutMs);
        } catch (Exception e) {
            log.warn("[HttpReranker] call failed, fallback to original order: {}", e.getMessage());
            return candidates;
        }
    }

    private List<RagCandidate> parseAndRerank(String resp, List<RagCandidate> original, int timeoutMs) {
        if (resp == null || resp.isBlank()) return original;
        try {
            JsonNode root = new ObjectMapper().readTree(resp);
            JsonNode arr = root.path("results");
            if (!arr.isArray()) {
                log.warn("[HttpReranker] response missing 'results' array");
                return original;
            }
            List<Scored> scored = new ArrayList<>();
            Iterator<JsonNode> it = arr.elements();
            while (it.hasNext()) {
                JsonNode n = it.next();
                int idx = n.path("index").asInt(-1);
                double score = n.path("relevance_score").asDouble(n.path("score").asDouble(0.0));
                if (idx >= 0 && idx < original.size()) {
                    scored.add(new Scored(idx, score));
                }
            }
            scored.sort(Comparator.comparingDouble((Scored s) -> s.score).reversed());
            List<RagCandidate> out = new ArrayList<>(scored.size());
            for (Scored s : scored) {
                RagCandidate c = original.get(s.idx);
                out.add(c.withScore(s.score, out.size()));
            }
            int topK = props.getRerank().getTopK();
            if (topK > 0 && out.size() > topK) return out.subList(0, topK);
            return out;
        } catch (Exception e) {
            log.warn("[HttpReranker] parse failed: {}", e.getMessage());
            return original;
        }
    }

    private record Scored(int idx, double score) {}
}
