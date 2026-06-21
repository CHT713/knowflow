package com.cht.llm.rag.rewrite;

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
 * HyDE 改写（规划，要谨慎用）。
 *
 * 思路：先让 LLM 写一段"假设答案"，用假设答案做向量召回。
 *
 * 关键安全设计：HyDE 的假设答案**只允许走向量通道**。
 *   - RewriteVariant.hydeAssumption() 把 channels 标成 VECTOR_ONLY；
 *   - RagOrchestrator 在多路召回时按 channels 过滤 BM25 / graph；
 *   - 这样 BM25 召回不会被假设答案里的伪关键词污染。
 *
 * 假设答案**不进入最终 prompt**：
 *   - RagPromptBuilder 只接收真实 chunk（来自 retrieverService），不接收任何 rewrite 输出；
 *   - 答案仍然由 AnswerVerifier 校验引用，唯一可信源是 ES 里的真实 chunk。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class HydeRewrite implements Rewriter {

    private static final String SYSTEM_PROMPT = """
            你是 HyDE 假设答案生成器。任务：基于用户问题，写一段 100~200 字的"假设答案"，
            用于辅助向量检索。
            要求：
              1) 用自然语言回答风格，不要堆砌关键词；
              2) 即使不确定也要写完整句子，因为是给向量检索用，不是给最终用户看；
              3) 只输出假设答案本身，不要任何解释、Markdown、代码块。
            """;

    private final RagProperties props;
    private final LlmProviderRouter router;

    @Override
    public List<RewriteVariant> expand(String question) {
        ChatClient client = router.client(props.getRewrite().getLlmProvider());
        if (client == null) throw new IllegalStateException("no llm client for hyde rewrite");
        int timeoutMs = props.getRewrite().getTimeoutMs() > 0 ? props.getRewrite().getTimeoutMs() : 6000;
        Prompt prompt = new Prompt(List.of(
                new org.springframework.ai.chat.messages.SystemMessage(SYSTEM_PROMPT),
                new org.springframework.ai.chat.messages.UserMessage(question)
        ));
        try {
            CompletableFuture<String> f = CompletableFuture.supplyAsync(() ->
                    client.prompt(prompt)
                            .options(OpenAiChatOptions.builder()
                                    .temperature(0.5)
                                    .maxTokens(384)
                                    .build())
                            .call().content()
            );
            String hyde = f.get(timeoutMs, TimeUnit.MILLISECONDS);
            List<RewriteVariant> out = new ArrayList<>();
            out.add(RewriteVariant.original(question));          // 原问题走全通道
            out.add(RewriteVariant.hydeAssumption(hyde.trim())); // 假设答案只走向量
            return out;
        } catch (TimeoutException te) {
            throw new RuntimeException("hyde timeout", te);
        } catch (Exception e) {
            throw new RuntimeException("hyde failed: " + e.getMessage(), e);
        }
    }
}
