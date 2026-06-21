package com.cht.llm.rag.rerank;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.cht.llm.LlmProviderRouter;
import com.cht.llm.rag.config.RagProperties;
import com.cht.llm.rag.retrieve.RagCandidate;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.Iterator;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * LLM-Judge 模式 Reranker：用 LLM 给 (query, chunk) 打分。
 *
 * 这是规划实现：当前项目里 rag.rerank.mode 默认 noop，这个类不会被调用。
 *
 * 跟真正的 cross-encoder 的区别：
 *   - 真 cross-encoder 用一个模型，query + chunk 拼成一对输入，模型内部 cross-attention；
 *   - 这里用通用 LLM + JSON 输出，让模型对每条 chunk 独立打分；
 *   - 效果会弱一些但比单纯向量相似度好；好处是不用单独部署 cross-encoder 服务。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class LlmJudgeReranker implements Reranker {

    private static final String SYSTEM_PROMPT = """
            你是 Query-Doc 相关性打分器。
            任务：对每条 (query, document) 给出 0~1 的相关性分数。
            要求：
              1) 0.0 完全无关；1.0 直接回答了 query
              2) 关键词命中但语义不相关 -> 给 0.2~0.4
              3) 语义相关但关键词不重合 -> 给 0.6~0.8
              4) 输出 JSON 数组：[{"index":0,"score":0.91}, ...]
              5) 不要任何解释、Markdown、代码块
            """;

    private final RagProperties props;
    private final LlmProviderRouter router;

    @Override
    public List<RagCandidate> rerank(String question, List<RagCandidate> candidates) {
        if (candidates == null || candidates.isEmpty()) return candidates;
        RagProperties.Rerank cfg = props.getRerank();
        if (!cfg.isEnabled()) return candidates;
        ChatClient client = router.client(cfg.getLlmProvider());
        if (client == null) {
            log.warn("[LlmJudgeReranker] no llm client, fallback to original order");
            return candidates;
        }
        int timeoutMs = cfg.getTimeoutMs() > 0 ? cfg.getTimeoutMs() : 6000;

        // 拼 prompt：query + 编号后的 chunks
        StringBuilder user = new StringBuilder();
        user.append("query: ").append(question).append("\n\ndocuments:\n");
        for (int i = 0; i < candidates.size(); i++) {
            RagCandidate c = candidates.get(i);
            String text = c.text() == null ? "" : c.text();
            if (text.length() > 800) text = text.substring(0, 800) + "...";
            user.append("[").append(i).append("] ").append(text).append("\n");
        }
        user.append("\n请按 JSON 数组输出每条 document 的相关性分数。");

        Prompt prompt = new Prompt(List.of(
                new org.springframework.ai.chat.messages.SystemMessage(SYSTEM_PROMPT),
                new org.springframework.ai.chat.messages.UserMessage(user.toString())
        ));
        try {
            CompletableFuture<String> f = CompletableFuture.supplyAsync(() ->
                    client.prompt(prompt)
                            .options(OpenAiChatOptions.builder()
                                    .temperature(0.0)
                                    .maxTokens(1024)
                                    .build())
                            .call().content()
            );
            String content = f.get(timeoutMs, TimeUnit.MILLISECONDS);
            return parseAndRerank(content, candidates);
        } catch (TimeoutException te) {
            log.warn("[LlmJudgeReranker] timeout, fallback");
            return candidates;
        } catch (Exception e) {
            log.warn("[LlmJudgeReranker] failed: {}", e.getMessage());
            return candidates;
        }
    }

    private List<RagCandidate> parseAndRerank(String content, List<RagCandidate> original) {
        if (content == null || content.isBlank()) return original;
        String s = content.trim();
        if (s.startsWith("```")) {
            int nl = s.indexOf('\n');
            if (nl > 0) s = s.substring(nl + 1);
            if (s.endsWith("```")) s = s.substring(0, s.length() - 3);
            s = s.trim();
        }
        int a = s.indexOf('[');
        int b = s.lastIndexOf(']');
        if (a < 0 || b <= a) return original;
        try {
            JsonNode arr = new ObjectMapper().readTree(s.substring(a, b + 1));
            if (!arr.isArray()) return original;
            List<Scored> scored = new ArrayList<>();
            Iterator<JsonNode> it = arr.elements();
            while (it.hasNext()) {
                JsonNode n = it.next();
                int idx = n.path("index").asInt(-1);
                double score = n.path("score").asDouble(0.0);
                if (idx >= 0 && idx < original.size()) {
                    scored.add(new Scored(idx, score));
                }
            }
            scored.sort(Comparator.comparingDouble((Scored s2) -> s2.score).reversed());
            List<RagCandidate> out = new ArrayList<>();
            for (Scored s2 : scored) {
                RagCandidate c = original.get(s2.idx);
                out.add(c.withScore(s2.score, out.size()));
            }
            int topK = props.getRerank().getTopK();
            if (topK > 0 && out.size() > topK) return out.subList(0, topK);
            return out;
        } catch (Exception e) {
            log.warn("[LlmJudgeReranker] parse failed: {}", e.getMessage());
            return original;
        }
    }

    private record Scored(int idx, double score) {}
}
