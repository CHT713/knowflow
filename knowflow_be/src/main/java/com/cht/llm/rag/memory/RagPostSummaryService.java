package com.cht.llm.rag.memory;

import com.cht.llm.LlmProviderRouter;
import com.cht.llm.rag.config.RagProperties;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.text.Normalizer;
import java.util.Arrays;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.stream.Collectors;

/**
 * 文章主题摘要服务。
 *
 * 当前实现（实诚说）：
 *   1) extractive-v1：标题 + 前 6 行有效文本 + Unicode 标准化 + 600 字符截断。
 *      仅作为 Query Understanding 的低成本主题提示，不能说成"高质量全文摘要"。
 *   2) LLM topic summary：agents.md §15 的扩展点已留好（llmTopicSummary=true 时启用），
 *      但当前默认 false → 仍走 extractive-v1 fallback。
 *      LLM 路径失败 / 超时统一回退 extractive-v1，绝不让 LLM 失败把发布/索引流程卡住。
 *
 * summary_type 字段约定（数据库层）：
 *   - "document"      extractive-v1 生成
 *   - "document_llm"  LLM 生成（agents.md §15 规划路径，暂未启用）
 *
 * 与 RagQueryAnalyzer 的协作：
 *   - Analyzer 在 loadPostSummary(postId) 时只读 summary_type="document" 的那一行；
 *   - "document_llm" 是未来的高阶字段，Analyzer 不读，避免 LLM 路径污染意图识别。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class RagPostSummaryService {

    private static final int MAX_SUMMARY_CHARS = 600;
    /** summary_type 字段：extractive-v1 写 "document"；LLM 路径写 "document_llm"。 */
    static final String TYPE_DOCUMENT = "document";
    static final String TYPE_DOCUMENT_LLM = "document_llm";
    /** extractive-v1 模型名，写到 RagPostSummary.modelName 方便回退时区分。 */
    static final String MODEL_EXTRACTIVE = "extractive-v1";

    private final RagPostSummaryMapper mapper;
    private final RagProperties props;
    /** LLM provider 路由：LLM topic summary 启用时从这里拿 client。当前默认未启用，可为 null。 */
    private final LlmProviderRouter llmRouter;

    public boolean isDocumentSummaryUpToDate(long postId, String contentSha256) {
        RagPostSummary existing = mapper.findDocumentSummary(postId);
        return existing != null
                && StringUtils.hasText(contentSha256)
                && Objects.equals(contentSha256, existing.getContentSha256());
    }

    public int refreshDocumentSummary(long postId, String contentSha256, String title, String markdown) {
        if (!StringUtils.hasText(markdown)) {
            return 0;
        }
        RagPostSummary existing = mapper.findDocumentSummary(postId);
        if (existing != null
                && StringUtils.hasText(contentSha256)
                && Objects.equals(contentSha256, existing.getContentSha256())) {
            return 0;
        }

        // agents.md §15：先尝试 LLM topic summary，失败回退 extractive-v1。
        // 当前默认 llmTopicSummary=false，所以总是走 extractive-v1；接口预留好，等真接 LLM
        // 时只改配置不改调用方。
        RagPostSummary summary = generateDocumentSummary(postId, contentSha256, title, markdown);

        // 先删旧 document 摘要（保留其他 summary_type 如 user-facing 简介不动）
        mapper.deleteByPostIdAndType(postId, TYPE_DOCUMENT);
        mapper.upsert(summary);
        return 1;
    }

    public void deleteByPostId(long postId) {
        mapper.deleteByPostId(postId);
    }

    /**
     * 生成 document summary。agents.md §15 路径：
     *   - llmTopicSummary=true  且 LLM 可用 → 走 LLM（带超时，超时回退 extractive-v1）
     *   - 其他情况                → extractive-v1
     */
    private RagPostSummary generateDocumentSummary(long postId, String contentSha256, String title, String markdown) {
        if (props.getSummary().isLlmTopicSummary() && llmRouter != null) {
            Optional<String> llmText = tryLlmTopicSummary(title, markdown);
            if (llmText.isPresent() && !llmText.get().isBlank()) {
                RagPostSummary s = new RagPostSummary();
                s.setPostId(postId);
                s.setContentSha256(contentSha256 == null ? "" : contentSha256);
                s.setSummaryType(TYPE_DOCUMENT_LLM);
                s.setHeadingPath("");
                s.setSummary(truncate(llmText.get(), props.getSummary().getLlmTargetChars()));
                s.setModelName(props.getSummary().getLlmProvider());
                return s;
            }
            log.warn("[RagPostSummaryService] LLM topic summary failed for postId={}, fallback to extractive-v1", postId);
        }
        // fallback: extractive-v1
        RagPostSummary s = new RagPostSummary();
        s.setPostId(postId);
        s.setContentSha256(contentSha256 == null ? "" : contentSha256);
        s.setSummaryType(TYPE_DOCUMENT);
        s.setHeadingPath("");
        s.setSummary(extractiveSummary(title, markdown));
        s.setModelName(MODEL_EXTRACTIVE);
        return s;
    }

    /**
     * LLM topic summary 调用（agents.md §15 路径）：
     *   - 异步跑 + 超时（避免 LLM 卡死把发布/索引流程吊死）
     *   - LLM 返回非空 → 包成 Optional
     *   - 失败 / 超时 / provider 没配齐 → 返回 Optional.empty()，由调用方回退 extractive-v1
     *
     * 注意：调用方 RagPostSummaryService.refreshDocumentSummary 通常已经被 RagIndexService 同步调用；
     * 这里仍然按异步+超时跑，是因为 LLM 慢/挂的概率不可忽略——宁可慢 8 秒也绝不让发布卡死。
     */
    private Optional<String> tryLlmTopicSummary(String title, String markdown) {
        String provider = props.getSummary().getLlmProvider();
        ChatClient client = llmRouter == null ? null : llmRouter.client(provider);
        if (client == null) {
            log.debug("[RagPostSummaryService] LLM provider={} 拿不到 client，跳过 LLM 路径", provider);
            return Optional.empty();
        }
        int timeoutMs = Math.max(1000, props.getSummary().getLlmTimeoutMs());
        String promptText = "你是 RAG 文章主题摘要助手。\n"
                + "任务：基于以下 Markdown 内容生成一段 300-600 字的中文主题摘要，"
                + "用于 RAG 系统判断用户问题是否与本文相关。\n"
                + "要求：覆盖核心概念、关键实体、章节范围、明显不属于本文的问题边界。"
                + "不要复述标题；不要输出与原文无关的内容。\n\n"
                + "标题：" + (title == null ? "" : title) + "\n\n"
                + "正文：\n" + markdown;
        try {
            CompletableFuture<String> future = CompletableFuture.supplyAsync(() ->
                    client.prompt()
                            .user(promptText)
                            .call()
                            .content()
            );
            String content = future.get(timeoutMs, TimeUnit.MILLISECONDS);
            return Optional.ofNullable(content);
        } catch (TimeoutException te) {
            log.warn("[RagPostSummaryService] LLM topic summary timeout ({} ms)", timeoutMs);
            return Optional.empty();
        } catch (Exception e) {
            log.warn("[RagPostSummaryService] LLM topic summary failed: {}", e.getMessage());
            return Optional.empty();
        }
    }

    private static String truncate(String value, int maxChars) {
        if (value == null || value.isBlank()) return "";
        if (value.length() <= maxChars) return value;
        return value.substring(0, maxChars);
    }

    String extractiveSummary(String title, String markdown) {
        String body = Arrays.stream(markdown.split("\\R+"))
                .map(String::trim)
                .filter(line -> !line.isBlank())
                .map(line -> line.replaceFirst("^#{1,6}\\s*", ""))
                .filter(line -> !line.matches("^[-*+]{3,}$"))
                .limit(6)
                .collect(Collectors.joining(" "));
        String prefix = StringUtils.hasText(title) ? title.trim() + ": " : "";
        String normalized = Normalizer.normalize(prefix + body, Normalizer.Form.NFKC)
                .replaceAll("\\s+", " ")
                .trim();
        if (normalized.length() <= MAX_SUMMARY_CHARS) {
            return normalized;
        }
        return normalized.substring(0, MAX_SUMMARY_CHARS);
    }
}
