package com.cht.llm;

import com.cht.llm.rag.config.RagProperties;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Component;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * LLM Provider 路由器：按 provider 名字返回对应的 ChatClient，懒构造 + 缓存。
 *
 * 用法：
 *   ChatClient client = llmProviderRouter.client("deepseek");   // 拿意图识别用的 client
 *   ChatClient main  = llmProviderRouter.activeClient();        // 拿主生成用的 client
 *
 * 三个 provider 的 bean 来源不一样：
 *   - deepseek  : spring-ai 自带 deepSeekChatModel
 *   - bailian   : LlmConfigClients#bailianChatModel
 *   - minmax    : LlmConfigClients#minmaxChatModel
 *
 * 如果某个 provider 没配齐（apiKey 是占位 / Bean 不存在），Router 会降级到 deepseek，
 * 不会让上层拿不到 client 而 NPE。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class LlmProviderRouter {

    private final RagProperties props;
    private final @Qualifier("deepSeekChatModel") ObjectProvider<ChatModel> deepSeekChatModel;
    private final ObjectProvider<ChatModel> bailianChatModel;
    private final ObjectProvider<ChatModel> minmaxChatModel;

    private final Map<String, ChatClient> cache = new ConcurrentHashMap<>();

    /**
     * 拿主生成用的 ChatClient：跟随 rag.llm.active 配置。
     */
    public ChatClient activeClient() {
        return client(props.getLlm().getActive());
    }

    /**
     * 按 provider 名字取 ChatClient；拿不到自动降级 deepseek。
     */
    public ChatClient client(String provider) {
        String key = normalize(provider);
        ChatClient cached = cache.get(key);
        if (cached != null) return cached;

        ChatClient built = build(key);
        if (built == null) {
            log.warn("[LlmProviderRouter] provider={} 不可用，降级到 deepseek", key);
            built = build("deepseek");
        }
        if (built == null) {
            // 极端情况：deepseek 也没了，再 bail 一次到 getIfAvailable
            ChatModel dm = deepSeekChatModel.getIfAvailable();
            if (dm != null) built = ChatClient.builder(dm).build();
        }
        if (built != null) cache.put(key, built);
        return built;
    }

    private ChatClient build(String key) {
        ChatModel model = switch (key) {
            case "bailian" -> bailianChatModel.getIfAvailable();
            case "minmax" -> minmaxChatModel.getIfAvailable();
            default -> deepSeekChatModel.getIfAvailable();
        };
        if (model == null) {
            log.debug("[LlmProviderRouter] provider={} 对应 ChatModel Bean 不存在", key);
            return null;
        }
        return ChatClient.builder(model).build();
    }

    private String normalize(String provider) {
        if (provider == null || provider.isBlank()) return "deepseek";
        String p = provider.trim().toLowerCase();
        return switch (p) {
            case "deepseek" -> "deepseek";
            case "bailian", "dashscope", "aliyun", "qwen" -> "bailian";
            case "minmax", "minimax", "abab" -> "minmax";
            default -> p;
        };
    }
}
