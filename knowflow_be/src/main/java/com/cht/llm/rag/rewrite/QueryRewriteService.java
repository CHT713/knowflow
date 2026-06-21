package com.cht.llm.rag.rewrite;

import com.cht.llm.rag.config.RagProperties;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * Query Rewrite 升级入口（规划；当前项目没有此模块的真实启用）。
 *
 * 当前真实情况：RagQueryAnalyzer.rewriteAndRetrieve() 只做口语词清洗，没有 LLM rewrite。
 *
 * 升级规划：
 *   - none       ：保持原行为（只做字符串清洗）—— 默认
 *   - multi-query：对同一个问题生成 N 个变体（不同侧重），分别检索再融合
 *   - step-back  ：用户问很细的问题但召回差时，先抽象成"整体流程"问题检索背景
 *   - hyde       ：先让模型生成假设答案，用假设答案只做向量召回（绝不进 BM25）
 *
 * 所有实现：失败 / 超时 / LLM 拿不到 client → 统一回退 [original(question)]（保底）。
 *
 * 注：返回值是 List<RewriteVariant> 而不是 List<String>，是为了让 HyDE 等模式
 *     能标记"假设答案只走某些通道"，避免 BM25 召回被伪关键词污染。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class QueryRewriteService {

    private final RagProperties props;
    private final NoneRewrite noneRewrite;
    private final MultiQueryRewrite multiQueryRewrite;
    private final StepBackRewrite stepBackRewrite;
    private final HydeRewrite hydeRewrite;

    public List<RewriteVariant> expand(String originalQuestion) {
        if (!props.getRewrite().isEnabled()) {
            return noneRewrite.expand(originalQuestion);
        }
        String mode = props.getRewrite().getMode() == null ? "none" : props.getRewrite().getMode().toLowerCase();
        return switch (mode) {
            case "multi-query" -> safeExpand(multiQueryRewrite, originalQuestion);
            case "step-back" -> safeExpand(stepBackRewrite, originalQuestion);
            case "hyde" -> safeExpand(hydeRewrite, originalQuestion);
            default -> noneRewrite.expand(originalQuestion);
        };
    }

    private List<RewriteVariant> safeExpand(Rewriter r, String q) {
        try {
            List<RewriteVariant> out = r.expand(q);
            if (out == null || out.isEmpty()) {
                return List.of(RewriteVariant.fallback(q));
            }
            return out;
        } catch (Exception e) {
            log.warn("[QueryRewriteService] {} expand failed, fallback to original: {}",
                    r.getClass().getSimpleName(), e.getMessage());
            return List.of(RewriteVariant.fallback(q));
        }
    }
}
