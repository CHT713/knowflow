package com.cht.llm.rag.rewrite;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.cht.llm.LlmProviderRouter;
import com.cht.llm.rag.config.RagProperties;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Multi-Query 改写（规划，未在生产启用）。
 *
 * 思路：对同一个问题生成 N 个不同侧重的变体，分别检索再 RRF 融合；
 * 解决"用户只用一个表达、但召回通道覆盖不全"的问题。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class MultiQueryRewrite implements Rewriter {

    private static final String SYSTEM_PROMPT = """
            你是 Query Rewriting 模块。任务：把用户问题改写成 N 个不同侧重的检索 query。
            要求：
              1) 每个变体都是完整的检索问句，保留核心实体；
              2) 变体之间要"互补"，不要换汤不换药：
                 - 一个变体强调主语
                 - 一个变体强调动作 / 字段
                 - 一个变体用更抽象的同义表达
              3) 输出必须是 JSON 数组：["变体1", "变体2", ...]
              4) 不要任何解释、Markdown、代码块
            """;

    private final RagProperties props;
    private final LlmProviderRouter router;

    @Override
    public List<RewriteVariant> expand(String question) {
        int n = Math.max(1, props.getRewrite().getMultiQueryCount());
        ChatClient client = router.client(props.getRewrite().getLlmProvider());
        if (client == null) throw new IllegalStateException("no llm client for multi-query rewrite");
        int timeoutMs = props.getRewrite().getTimeoutMs() > 0 ? props.getRewrite().getTimeoutMs() : 6000;
        String userPrompt = "原问题：" + question + "\n请生成" + n + "个变体，按 JSON 数组输出。";
        Prompt prompt = new Prompt(List.of(
                new org.springframework.ai.chat.messages.SystemMessage(SYSTEM_PROMPT),
                new org.springframework.ai.chat.messages.UserMessage(userPrompt)
        ));
        try {
            CompletableFuture<String> f = CompletableFuture.supplyAsync(() ->
                    client.prompt(prompt)
                            .options(OpenAiChatOptions.builder()
                                    .temperature(0.7)
                                    .maxTokens(256)
                                    .build())
                            .call().content()
            );
            String content = f.get(timeoutMs, TimeUnit.MILLISECONDS);
            List<String> variants = parseArray(content);
            // 把原问题放第一位（primary=true），LLM 生成的变体是补充
            List<RewriteVariant> out = new ArrayList<>();
            out.add(RewriteVariant.original(question));
            for (String v : variants) {
                if (!v.equalsIgnoreCase(question)) {
                    out.add(RewriteVariant.multiQuery(v));
                }
            }
            return out;
        } catch (TimeoutException te) {
            throw new RuntimeException("multi-query timeout", te);
        } catch (Exception e) {
            throw new RuntimeException("multi-query failed: " + e.getMessage(), e);
        }
    }

    private static List<String> parseArray(String content) {
        List<String> out = new ArrayList<>();
        if (content == null) return out;
        String s = content.trim();
        if (s.startsWith("```")) {
            int nl = s.indexOf('\n');
            if (nl > 0) s = s.substring(nl + 1);
            if (s.endsWith("```")) s = s.substring(0, s.length() - 3);
            s = s.trim();
        }
        int a = s.indexOf('[');
        int b = s.lastIndexOf(']');
        if (a < 0 || b <= a) return out;
        try {
            JsonNode arr = new ObjectMapper().readTree(s.substring(a, b + 1));
            if (arr.isArray()) {
                Iterator<JsonNode> it = arr.elements();
                while (it.hasNext()) {
                    String t = it.next().asText("");
                    if (!t.isBlank()) out.add(t.trim());
                }
            }
        } catch (Exception e) {
            log.warn("[MultiQueryRewrite] parse array failed: {}", e.getMessage());
        }
        return out;
    }
}
