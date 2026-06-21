package com.cht.llm.rag.self;

import com.cht.llm.LlmProviderRouter;
import com.cht.llm.rag.config.RagProperties;
import com.cht.llm.rag.retrieve.RagCandidate;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.stereotype.Component;

import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Self-RAG 的后置环节：答案校验。
 *
 * ============================================================
 * v2 边界（用户最终决定）：
 *   LLM 不再输出 [chunkId=...] 标记（RagPromptBuilder 改写：纯自然语言 + 无 References 段），
 *   所以"答案里抽 chunkId"这个老路径不再适用。
 *
 *   v2 含义下 verifier 的新职责：
 *     - 校验答案非空、evidence 非空
 *     - 校验答案"基于 evidence"——用 lexical（前 80 字命中 evidence 子串比例）做粗略检查
 *     - SUMMARY 路径额外要求答案 lexical 命中 ≥ 2 个不同 chunk（防"全文主旨是 X"单点假摘要）
 *     - citations 入参改成"retrievedChunkIds"（来自 evidence 候选），用于 trace 记录 + LLM judge
 *
 *   旧 verify(answer, evidence) / verify(answer, evidence, analysis) 标 @Deprecated，
 *   内部仍从 answer 文本抽 chunkId 走老路径——保留兼容不让老测试/老调用方破。
 * ============================================================
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class AnswerVerifier {

    private static final Pattern CITE = Pattern.compile(
            "(?:\\[)?chunkId=([^\\]\\s,]+)(?:\\])?");
    private final RagProperties props;
    /** 升级规划注入：LLM judge 钩子。MVP 路径不调它（开关默认 false）。 */
    private final LlmProviderRouter llmRouter;

    private static final String LLM_JUDGE_PROMPT = """
            你是答案-证据语义一致性 judge。任务：判断答案中带引用的句子是否真的被对应 evidence 语义支持。
            输入：
              - answer_sentence: 答案中的一句话
              - evidence_text : 引用对应的 evidence 文本
            要求：
              1) 0.0 表示完全不支持（编造/矛盾）；0.5 含糊；1.0 完全支持
              2) 关键词相同但语义不相关（如问"为什么"答"是什么"）→ 给 0.2~0.4
              3) 输出必须是 JSON：{"score": 0.7, "reason": "..."}
              4) 不要任何解释、Markdown、代码块
            """;

    @Data
    @AllArgsConstructor
    public static class VerifyResult {
        private boolean valid;
        private double supportScore;
        private List<String> citedChunkIds;
        private List<String> invalidCitations;
        private String reason;
    }

    /**
     * 旧入口：仅靠 answer 文本里抽 chunkId。保留兼容（其他测试、外部调用方仍可用）。
     */
    @Deprecated
    public VerifyResult verify(String answer, List<RagCandidate> evidence) {
        return verify(answer, evidence, (QueryAnalysis) null);
    }

    /**
     * 旧入口：带 intent 但仍靠 answer 文本抽。保留兼容。
     */
    @Deprecated
    public VerifyResult verify(String answer, List<RagCandidate> evidence, QueryAnalysis analysis) {
        return verify(answer, evidence, analysis, extractCitedFromText(answer));
    }

    /**
     * v2 主入口：citations 是 evidence 候选的 chunkId 列表（来自 RagOrchestrator）。
     * verifier 用来诊断"答案是否基于 evidence"（lexical 命中比例 / SUMMARY 跨 chunk 覆盖），
     * 不再从 answer 文本里抽 chunkId（v2 边界下 LLM 不输出 chunkId）。
     */
    public VerifyResult verify(String answer,
                               List<RagCandidate> evidence,
                               QueryAnalysis analysis,
                               List<String> citations) {
        QueryIntent intent = analysis != null ? analysis.getIntent() : null;
        if (intent == QueryIntent.SUMMARY || intent == QueryIntent.GRAPH_GLOBAL) {
            return verifySummaryIntent(answer, evidence, intent, citations);
        }
        return verifyFactIntent(answer, evidence, citations);
    }

    /**
     * v2 事实问答路径：
     *   - 答案空 / 证据空 → invalid
     *   - 答案必须 lexical 命中 evidence（前 80 字命中 evidence 子串比例），
     *     分数 < minAnswerSupportScore（默认 0.6）→ invalid
     *   - citations（来自 candidates）作为"本次命中 chunk 列表"用于 trace，不参与 valid 判定
     *     （因为 v2 LLM 不输出 chunkId，无法从 answer 反推）
     */
    private VerifyResult verifyFactIntent(String answer, List<RagCandidate> evidence, List<String> citations) {
        if (answer == null || answer.isBlank()) {
            return new VerifyResult(false, 0.0, List.of(), List.of(), "空答案");
        }
        if (evidence == null || evidence.isEmpty()) {
            return new VerifyResult(false, 0.0, List.of(), List.of(), "没有证据");
        }

        // lexical：答案前 80 字命中 evidence 子串比例（v2 唯一硬护栏）
        double lexical = lexicalSupport(answer, evidence);
        // base 仅用于 trace 评分，不再作为 valid 强卡（v2 边界下 citations 总是 = evidence 全部）
        double base = Math.min(1.0, (double) safeSize(citations) / Math.max(1, evidence.size()));
        double score = 0.5 * base + 0.5 * lexical;

        // LLM judge 钩子（默认不跑）
        String reason = "MVP base+lexical";
        if (props.getQuality().isVerifierLlmJudge()) {
            try {
                Set<String> citedSet = citations == null ? Set.of() : new LinkedHashSet<>(citations);
                double llmScore = llmJudgeSupport(answer, evidence, citedSet);
                score = 0.6 * score + 0.4 * llmScore;
                reason = "MVP base+lexical + LLM judge";
            } catch (Exception e) {
                log.warn("[AnswerVerifier] LLM judge failed, keep MVP score: {}", e.getMessage());
                reason = "MVP base+lexical (LLM judge failed: " + e.getMessage() + ")";
            }
        }

        boolean ok = score >= props.getQuality().getMinAnswerSupportScore();
        List<String> citedForRecord = citations == null ? List.of() : new ArrayList<>(citations);
        return new VerifyResult(ok, score, citedForRecord, List.of(),
                ok ? "OK" : (reason + "，支持度不足"));
    }

    /**
     * v2 SUMMARY 路径：
     *   - 答案空 / 证据空 → invalid
     *   - 答案必须 lexical 命中 ≥ 2 个不同 evidence chunk（防"全文主旨是 X"单点假摘要）
     *   - 不受全局 min-answer-support-score 控制（保留 rag.md 原则 1：SUMMARY 单独放宽）
     */
    private VerifyResult verifySummaryIntent(String answer,
                                              List<RagCandidate> evidence,
                                              QueryIntent intent,
                                              List<String> citations) {
        if (answer == null || answer.isBlank()) {
            return new VerifyResult(false, 0.0, List.of(), List.of(), "空答案");
        }
        if (evidence == null || evidence.isEmpty()) {
            return new VerifyResult(false, 0.0, List.of(), List.of(), "没有证据");
        }
        // 关键校验：答案 lexical 命中 evidence 的不同 chunk 数 ≥ 2
        int coveredChunks = countCoveredEvidenceChunks(answer, evidence);
        boolean coverEnough = coveredChunks >= 2;
        // 评分 = 命中数 / max(2, evidence 数)，便于 trace 观察
        double score = Math.min(1.0, (double) coveredChunks / Math.max(2.0, evidence.size()));
        String reason = "SUMMARY chunkId-cover=" + coveredChunks + "/" + evidence.size()
                + " (min=" + props.getQuality().getMinSummaryCoverage() + ")";
        List<String> citedForRecord = citations == null ? List.of() : new ArrayList<>(citations);
        return new VerifyResult(coverEnough, score, citedForRecord, List.of(),
                coverEnough ? "OK [" + intent + "]" : (reason + "，覆盖不足"));
    }

    /** 统计答案前 200 字 token 命中 evidence 的不同 chunk 数（v2 SUMMARY 路径用）。 */
    private static int countCoveredEvidenceChunks(String answer, List<RagCandidate> evidence) {
        if (answer == null || answer.isBlank() || evidence == null || evidence.isEmpty()) return 0;
        String head = answer.length() > 200 ? answer.substring(0, 200) : answer;
        String[] tokens = head.split("\\s+|[，。；、？！（）()【】\\[\\]\\.,;:!?]");
        Set<String> hitChunkIds = new LinkedHashSet<>();
        for (String t : tokens) {
            if (t == null || t.length() < 2) continue;
            for (RagCandidate c : evidence) {
                if (c.text() != null && c.text().contains(t)) {
                    hitChunkIds.add(c.chunkId());
                }
            }
        }
        return hitChunkIds.size();
    }

    private static int safeSize(List<?> list) {
        return list == null ? 0 : list.size();
    }

    private static List<String> extractCitedFromText(String answer) {
        if (answer == null || answer.isBlank()) {
            return List.of();
        }
        Set<String> cited = new LinkedHashSet<>();
        Matcher m = CITE.matcher(answer);
        while (m.find()) {
            cited.add(m.group(1).trim());
        }
        return new ArrayList<>(cited);
    }

    private static double lexicalSupport(String answer, List<RagCandidate> evidence) {
        if (evidence.isEmpty()) return 0.0;
        if (answer == null) return 0.0;
        String head = answer.length() > 80 ? answer.substring(0, 80) : answer;
        String[] tokens = head.split("\\s+|[，。；、？！（）()【】\\[\\]\\.,;:!?]");
        int hit = 0, total = 0;
        for (String t : tokens) {
            if (t == null || t.length() < 2) continue;
            total++;
            for (RagCandidate c : evidence) {
                if (c.text() != null && c.text().contains(t)) { hit++; break; }
            }
        }
        if (total == 0) return 0.0;
        return Math.min(1.0, (double) hit / total);
    }

    /**
     * LLM judge 钩子（升级规划，未启用）：对每条引用句 × evidence 做语义一致性打分，取平均。
     * 失败 / 超时 → 抛异常由调用方回退 MVP 路径。
     */
    private double llmJudgeSupport(String answer, List<RagCandidate> evidence, Set<String> cited) {
        Map<String, RagCandidate> byId = new HashMap<>();
        for (RagCandidate c : evidence) byId.put(c.chunkId(), c);

        List<Double> scores = new ArrayList<>();
        for (String id : cited) {
            RagCandidate c = byId.get(id);
            if (c == null) continue;
            String sent = extractCitedSentence(answer, id);
            String evText = c.text() == null ? "" : c.text();
            if (evText.length() > 800) evText = evText.substring(0, 800) + "...";
            double s = callLlmJudge(sent, evText);
            scores.add(s);
        }
        if (scores.isEmpty()) return 0.0;
        return scores.stream().mapToDouble(Double::doubleValue).average().orElse(0.0);
    }

    /** 从答案中抓 [chunkId=xxx#y] 紧跟的那句话（粗略：chunkId 到下一个 . / 。 / [ 之间的内容） */
    private static String extractCitedSentence(String answer, String chunkId) {
        if (answer == null) return "";
        int idx = answer.indexOf("[chunkId=" + chunkId + "]");
        if (idx < 0) return "";
        int start = idx + ("[chunkId=" + chunkId + "]").length();
        int end = answer.length();
        for (String sep : new String[]{".", "。", "[", "\n"}) {
            int p = answer.indexOf(sep, start);
            if (p > 0 && p < end) end = p;
        }
        String s = answer.substring(start, end).trim();
        return s.length() > 200 ? s.substring(0, 200) : s;
    }

    private double callLlmJudge(String answerSentence, String evidenceText) {
        ChatClient client = llmRouter.client(props.getVerifier().getLlmProvider());
        if (client == null) throw new IllegalStateException("no llm client for verifier judge");
        int timeoutMs = props.getVerifier().getTimeoutMs() > 0 ? props.getVerifier().getTimeoutMs() : 6000;
        Prompt prompt = new Prompt(List.of(
                new org.springframework.ai.chat.messages.SystemMessage(LLM_JUDGE_PROMPT),
                new org.springframework.ai.chat.messages.UserMessage(
                        "answer_sentence: " + answerSentence + "\nevidence_text: " + evidenceText)
        ));
        try {
            CompletableFuture<String> f = CompletableFuture.supplyAsync(() ->
                    client.prompt(prompt)
                            .options(OpenAiChatOptions.builder().temperature(0.0).maxTokens(128).build())
                            .call().content()
            );
            String resp = f.get(timeoutMs, TimeUnit.MILLISECONDS);
            return parseJudgeScore(resp);
        } catch (TimeoutException te) {
            throw new RuntimeException("verifier LLM judge timeout", te);
        } catch (Exception e) {
            throw new RuntimeException("verifier LLM judge failed: " + e.getMessage(), e);
        }
    }

    private static double parseJudgeScore(String content) {
        if (content == null) return 0.0;
        String s = content.trim();
        if (s.startsWith("```")) {
            int nl = s.indexOf('\n');
            if (nl > 0) s = s.substring(nl + 1);
            if (s.endsWith("```")) s = s.substring(0, s.length() - 3);
            s = s.trim();
        }
        int a = s.indexOf('{');
        int b = s.lastIndexOf('}');
        if (a < 0 || b <= a) return 0.0;
        try {
            com.fasterxml.jackson.databind.ObjectMapper m = new com.fasterxml.jackson.databind.ObjectMapper();
            com.fasterxml.jackson.databind.JsonNode node = m.readTree(s.substring(a, b + 1));
            return Math.max(0.0, Math.min(1.0, node.path("score").asDouble(0.0)));
        } catch (Exception e) {
            return 0.0;
        }
    }
}