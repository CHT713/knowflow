package com.cht.llm.rag.eval;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.cht.llm.rag.retrieve.*;
import com.cht.llm.rag.self.QueryAnalysis;
import com.cht.llm.rag.self.RagQueryAnalyzer;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Component;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.stream.Collectors;

/**
 * 评测 runner：读取 src/test/resources/rag/rag_eval_cases.jsonl，
 * 对每条 case 跑：
 *   - RagQueryAnalyzer.analyze(question) -> 比对 expectIntent
 *   - RagRetrieverService.retrieve(postId, question) -> 拿到 chunkIds
 *   - RetrievalEvaluator.evaluate -> 比对 expectDecision（Accept/Expand/Refuse/Rewrite）
 *
 * 输出格式（每行 JSON）：
 *   {"id":"...","intent":"...","actualIntent":"...","decision":"...","actualDecision":"...","chunks":[...],
 *    "expectAction":"...","actualAction":"...","pass":true|false}
 *
 * 跑法：
 *   mvn -Dtest=RagEvalRunnerTest test
 * 或者作为独立 main：
 *   new RagEvalRunner(...).run();
 *
 * 缺省 rag.eval.enabled=false，避免业务上下文里自动跑。
 */
@Slf4j
@Component
@ConditionalOnProperty(prefix = "rag.eval", name = "enabled", havingValue = "true")
@RequiredArgsConstructor
public class RagEvalRunner {

    private final RagQueryAnalyzer analyzer;
    private final RagRetrieverService retrieverService;
    private final RetrievalEvaluator evaluator;
    private final ObjectMapper objectMapper;

    public List<EvalReport> run() {
        return run("rag/rag_eval_cases.jsonl");
    }

    public List<EvalReport> run(String classpathResource) {
        List<EvalReport> reports = new ArrayList<>();
        try (BufferedReader br = new BufferedReader(
                new InputStreamReader(
                        new ClassPathResource(classpathResource).getInputStream(),
                        StandardCharsets.UTF_8))) {
            String line;
            while ((line = br.readLine()) != null) {
                if (line.isBlank()) continue;
                JsonNode node = objectMapper.readTree(line);
                reports.add(evalOne(node));
            }
        } catch (Exception e) {
            log.warn("Eval runner load cases failed: {}", e.getMessage());
        }
        return reports;
    }

    private EvalReport evalOne(JsonNode node) {
        String id = text(node, "id");
        long postId = node.path("postId").asLong(0L);
        String question = text(node, "question");
        String expectIntent = text(node, "expectIntent");
        String expectDecision = text(node, "expectDecision");
        String expectAction = text(node, "expectAction");

        // 1) Self-RAG 分析
        QueryAnalysis a = analyzer.analyze(question);
        String actualIntent = a.getIntent().name();

        // 2) CRAG 检索 + 评估
        List<RagCandidate> cands = List.of();
        RetrievalDecision decision = RetrievalDecision.REFUSE;
        if (a.isNeedRetrieval()) {
            cands = retrieverService.retrieve(postId, a.getRewrittenQuery());
            decision = evaluator.evaluate(cands, question, a).decision();
        }
        List<String> chunkIds = cands.stream().map(RagCandidate::chunkId).collect(Collectors.toList());

        // 3) 计算 actualAction：决策 -> action
        String actualAction = switch (decision) {
            case ACCEPT, EXPAND_CONTEXT -> "ANSWER";
            case REWRITE_AND_RETRY -> "RETRY";
            case REFUSE -> "REFUSE";
        };

        boolean pass =
                Objects.equals(expectIntent, actualIntent) &&
                (expectDecision == null || expectDecision.isBlank()
                        || decision.name().equals(expectDecision) || mapDecision(decision).equals(expectDecision)) &&
                (expectAction == null || expectAction.isBlank() || expectAction.equals(actualAction));

        EvalReport r = new EvalReport();
        r.id = id;
        r.intent = expectIntent;
        r.actualIntent = actualIntent;
        r.decision = expectDecision;
        r.actualDecision = decision.name();
        r.chunks = chunkIds;
        r.expectAction = expectAction;
        r.actualAction = actualAction;
        r.pass = pass;
        return r;
    }

    /** 评测 case 里的 expectDecision 用了 ACCEPT/EXPAND/REFUSE 等简写，做一次归一化 */
    private String mapDecision(RetrievalDecision d) {
        return switch (d) {
            case ACCEPT -> "ACCEPT";
            case EXPAND_CONTEXT -> "EXPAND";
            case REWRITE_AND_RETRY -> "REWRITE";
            case REFUSE -> "REFUSE";
        };
    }

    private static String text(JsonNode n, String f) {
        JsonNode v = n.get(f);
        return v == null || v.isNull() ? null : v.asText();
    }

    /** 评测结果模型 */
    public static class EvalReport {
        public String id;
        public String intent;
        public String actualIntent;
        public String decision;
        public String actualDecision;
        public List<String> chunks;
        public String expectAction;
        public String actualAction;
        public boolean pass;

        public String toJson(ObjectMapper om) {
            try {
                ObjectNode n = om.createObjectNode();
                n.put("id", id);
                n.put("intent", intent);
                n.put("actualIntent", actualIntent);
                n.put("decision", decision);
                n.put("actualDecision", actualDecision);
                n.putArray("chunks").addAll(chunks.stream()
                        .map(s -> om.getNodeFactory().textNode(s))
                        .collect(Collectors.toList()));
                n.put("expectAction", expectAction);
                n.put("actualAction", actualAction);
                n.put("pass", pass);
                return om.writeValueAsString(n);
            } catch (Exception e) {
                return "{}";
            }
        }
    }
}
