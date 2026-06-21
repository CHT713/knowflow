package com.cht.llm;

import com.cht.llm.rag.config.RagProperties;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.openai.OpenAiChatModel;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.ai.openai.api.OpenAiApi;
import org.springframework.ai.model.tool.ToolCallingManager;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.retry.support.RetryTemplate;

import io.micrometer.observation.ObservationRegistry;

/**
 * 自定义 LLM ChatModel 客户端注册（bailian / minmax）。
 *
 * 设计动机：
 *   1) spring.ai.openai.* 那一段配置当前被百炼 embedding 占着（base-url 指向 dashscope），
 *      再加一个 OpenAI 兼容 provider 会撞配置。
 *   2) spring-ai 没有 MiniMax 官方 starter，但 MiniMax 走的是 OpenAI 兼容协议，
 *      所以我们自己 new OpenAiApi + OpenAiChatModel，零侵入。
 *   3) 这两个 Bean 都是"配齐才注册"（@ConditionalOnProperty），
 *      没配齐也不会让 Spring 启动失败——Router 会跳过它们并降级到 deepseek。
 *
 * DeepSeek 不在这里注册，走 spring-ai 自带 starter 的 deepSeekChatModel Bean。
 */
@Slf4j
@Configuration
public class LlmConfigClients {

    /**
     * 百炼 ChatModel。base-url 用 dashscope 的 OpenAI 兼容模式。
     * 走类构造而不是 @ConditionalOnBean，避免启动时拉不起网络就崩。
     */
    @Bean("bailianChatModel")
    @ConditionalOnProperty(name = "rag.llm.providers.bailian.api-key")
    public ChatModel bailianChatModel(RagProperties props,
                                      ToolCallingManager toolCallingManager,
                                      RetryTemplate retryTemplate,
                                      ObservationRegistry observationRegistry) {
        RagProperties.Llm.Provider p = props.getLlm().getProviders().getBailian();
        if (p == null || !p.isEnabled() || !p.isConfigured()) {
            log.warn("[LlmConfigClients] bailian 未启用或 api-key 占位，跳过注册。");
            return null;
        }
        log.info("[LlmConfigClients] 注册 bailian ChatModel, baseUrl={}, model={}", p.getBaseUrl(), p.getChatModel());
        return buildOpenAiChatModel(p, toolCallingManager, retryTemplate, observationRegistry);
    }

    /**
     * MiniMax ChatModel。base-url 走 MiniMax 的 OpenAI 兼容端点。
     */
    @Bean("minmaxChatModel")
    @ConditionalOnProperty(name = "rag.llm.providers.minmax.api-key")
    public ChatModel minmaxChatModel(RagProperties props,
                                     ToolCallingManager toolCallingManager,
                                     RetryTemplate retryTemplate,
                                     ObservationRegistry observationRegistry) {
        RagProperties.Llm.Provider p = props.getLlm().getProviders().getMinmax();
        if (p == null || !p.isEnabled() || !p.isConfigured()) {
            log.warn("[LlmConfigClients] minmax 未启用或 api-key 占位，跳过注册。");
            return null;
        }
        log.info("[LlmConfigClients] 注册 minmax ChatModel, baseUrl={}, model={}", p.getBaseUrl(), p.getChatModel());
        return buildOpenAiChatModel(p, toolCallingManager, retryTemplate, observationRegistry);
    }

    private OpenAiChatModel buildOpenAiChatModel(RagProperties.Llm.Provider p,
                                              ToolCallingManager toolCallingManager,
                                              RetryTemplate retryTemplate,
                                              ObservationRegistry observationRegistry) {
        int timeoutMs = Math.max(1000, p.getTimeoutMsSafe());
        OpenAiApi api = OpenAiApi.builder()
                .baseUrl(p.getBaseUrl())
                .apiKey(p.getApiKey())
                .completionsPath("/chat/completions")
                .build();
        OpenAiChatOptions options = OpenAiChatOptions.builder()
                .model(p.getChatModel())
                .temperature(0.0)
                .build();
        // Spring AI 1.0.3 构造签名：OpenAiApi, OpenAiChatOptions, ToolCallingManager, RetryTemplate, ObservationRegistry
        // 三个非 null 依赖（toolCallingManager / retryTemplate / observationRegistry）都从 Spring 容器注入
        // Spring AI autoconfig（spring-ai-autoconfigure-model-tool / -retry / -chat-observation）会注册对应 bean
        return new OpenAiChatModel(api, options, toolCallingManager, retryTemplate, observationRegistry);
    }
}
