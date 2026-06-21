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
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Step-Back 改写（规划）。
 *
 * 思路：用户问很细的问题（"HashMap put 流程里扰动函数是干嘛的"），向量召回容易漏；
 * 先用 LLM 抽象成"HashMap put 整体流程是什么"，拿背景证据，再让主路径细召回。
 * 这样同时拿到 coarse + fine 两层证据。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class StepBackRewrite implements Rewriter {

    private static final String SYSTEM_PROMPT = """
            你是 Query Step-Back 模块。任务：把用户细粒度问题抽象成 1-2 个更宏观的问题。
            要求：
              1) 抽象问题要包含原问题的核心实体；
              2) 抽象层级"上抬一步"——从细节到机制/原理/流程；
              3) 输出 JSON：{"abstracted":["问题1","问题2"]}
              4) 不要任何解释、Markdown、代码块
            """;

    private final RagProperties props;
    private final LlmProviderRouter router;

    @Override
    public List<RewriteVariant> expand(String question) {
        ChatClient client = router.client(props.getRewrite().getLlmProvider());
        if (client == null) throw new IllegalStateException("no llm client for step-back rewrite");
        int timeoutMs = props.getRewrite().getTimeoutMs() > 0 ? props.getRewrite().getTimeoutMs() : 6000;
        Prompt prompt = new Prompt(List.of(
                new org.springframework.ai.chat.messages.SystemMessage(SYSTEM_PROMPT),
                new org.springframework.ai.chat.messages.UserMessage("原问题：" + question)
        ));
        try {
            CompletableFuture<String> f = CompletableFuture.supplyAsync(() ->
                    client.prompt(prompt)
                            .options(OpenAiChatOptions.builder()
                                    .temperature(0.3)
                                    .maxTokens(256)
                                    .build())
                            .call().content()
            );
            String content = f.get(timeoutMs, TimeUnit.MILLISECONDS);
            List<String> abstracted = parseAbstracted(content);
            List<RewriteVariant> out = new ArrayList<>();
            out.add(RewriteVariant.original(question));
            for (String a : abstracted) {
                if (!a.equalsIgnoreCase(question)) {
                    out.add(RewriteVariant.stepBack(a));
                }
            }
            return out;
        } catch (TimeoutException te) {
            throw new RuntimeException("step-back timeout", te);
        } catch (Exception e) {
            throw new RuntimeException("step-back failed: " + e.getMessage(), e);
        }
    }

    private static List<String> parseAbstracted(String content) {
        List<String> out = new ArrayList<>();
        if (content == null) return out;
        String s = content.trim();
        if (s.startsWith("```")) {
            int nl = s.indexOf('\n');
            if (nl > 0) s = s.substring(nl + 1);
            if (s.endsWith("```")) s = s.substring(0, s.length() - 3);
            s = s.trim();
        }
        int a = s.indexOf('{');
        int b = s.lastIndexOf('}');
        if (a < 0 || b <= a) return out;
        try {
            JsonNode node = new ObjectMapper().readTree(s.substring(a, b + 1));
            JsonNode arr = node.path("abstracted");
            if (arr.isArray()) arr.forEach(n -> {
                String t = n.asText("");
                if (!t.isBlank()) out.add(t.trim());
            });
        } catch (Exception e) {
            log.warn("[StepBackRewrite] parse failed: {}", e.getMessage());
        }
        return out;
    }
}
