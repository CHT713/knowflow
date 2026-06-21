package com.cht.llm.rag.retrieve;

import com.cht.llm.rag.config.RagProperties;
import com.cht.llm.rag.self.QueryAnalysis;
import com.cht.llm.rag.self.QueryIntent;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.*;
import java.util.stream.Collectors;

/**
 * CRAG 检索质量评估器。
 *
 * ============================================================
 * 改造（v2 → v3）：
 *   1) evaluate() 现在要求传入 question（用户原始问题），用于真实计算"关键词覆盖率"。
 *      旧版本因为 evaluate() 拿不到 question，被迫用 headingPath 集合多样性当 proxy——是降级实现。
 *      新版用 question 真切词（中文按字符 2-gram + 英文/数字按 token）算"多少查询关键词在 top3 候选里出现"，
 *      这才是"关键词覆盖"该有的语义。
 *
 *   2) 仍然综合 6 个维度（保留了 v2 的多维度评分框架）：
 *     1) 是否有候选                                 （硬性）
 *     2) 是否被多通道命中（vector + bm25 双路支持）  （信任度）
 *     3) top1 与 top2 差距                          （突出度）
 *     4) query 关键词覆盖率                          （相关性，真实）
 *     5) headingPath 集中度                         （是否在同小节）
 *     6) 是否满足 image/table/code 等证据类型要求    （用户偏好匹配）
 *
 *   3) evaluateSummary 软门槛改造（v3.1）：
 *      旧版：`candidateCount >= minCov && distinctHeadings >= 2` 硬拒——只要 chunk 不够就直接 REFUSE，
 *            导致"这篇知文主要讲什么"这类问题在稀疏 chunk 下无证据可用。
 *      新版：硬错（cross-post / empty text / zero candidates）才 REFUSE；
 *            chunk 不足时仍 ACCEPT + confidence 降级 + trace 标 `summary:below-coverage`，
 *            让下游 AnswerVerifier 兜底，trace 看得到"勉强放行"路径。
 *
 *   输出仍然是 ACCEPT / EXPAND_CONTEXT / REWRITE_AND_RETRY / REFUSE 四种。
 *
 * ============================================================
 * 向后兼容：
 *   - evaluate(candidates)               ：保留，内部走 evaluate(candidates, null, null)，question fallback 到 headingPath proxy
 *   - evaluate(candidates, analysis)     ：保留，内部走 evaluate(candidates, null, analysis)
 *   - evaluateAfterRetry(candidates)     ：保留，内部走 evaluateAfterRetry(candidates, null)
 *   - evaluateRich(candidates, analysis) ：保留，内部委托新 evaluate
 *
 * 推荐用法（主入口）：evaluate(candidates, question, analysis)
 *   - EvaluateStage 会把 EvidenceContext 里的 question 透传过来
 *   - RagEvalRunner 会把 case 里的 question 传过来
 * ============================================================
 */
@Component
@RequiredArgsConstructor
public class RetrievalEvaluator {

    private final RagProperties props;

    // ============================================================
    // 主入口（v3 推荐用法）
    // ============================================================

    /**
     * 综合判断（带 question + analysis）：question 用于真实计算关键词覆盖，analysis 用于证据类型偏好。
     * @param question 用户原始问题（可为 null，但 null 时 keywordCoverageScore 走 headingPath proxy）
     */
    public EvaluateResult evaluate(List<RagCandidate> candidates, String question, QueryAnalysis analysis) {
        QueryIntent intent = analysis != null ? analysis.getIntent() : null;
        boolean isSummaryIntent = intent == QueryIntent.SUMMARY || intent == QueryIntent.GRAPH_GLOBAL;

        // agents.md §3：SUMMARY / GRAPH_GLOBAL 走独立 evaluateSummary 分支（理由 + 评分维度显式化）
        // v3.1：SUMMARY/GRAPH_GLOBAL 的"无候选"也走 evaluateSummary，让它自己打 reasonTag=summary:in-post-empty，
        //       与 cross-post / empty text 等其它 REFUSE 原因区分开（trace 友好）。
        if (isSummaryIntent) {
            return evaluateSummary(candidates, analysis, intent);
        }

        if (candidates == null || candidates.isEmpty()) {
            return new EvaluateResult(RetrievalDecision.REFUSE, 0.0, "no candidates", List.of("evidence"));
        }

        return evaluateFact(candidates, question, analysis);
    }

    /**
     * 事实问答评估（agents.md §3 evaluateFact）：保留现有 dual-channel / margin /
     * keyword coverage / evidence type 逻辑，不因 SUMMARY 修复而改变事实问答行为。
     */
    private EvaluateResult evaluateFact(List<RagCandidate> candidates, String question, QueryAnalysis analysis) {
        // 各维度打分（0-1）
        double dualChannelScore = dualChannelHitScore(candidates);
        double marginScore = top1Top2MarginScore(candidates);
        double keywordScore = keywordCoverageScore(question, candidates);
        double concentrationScore = headingConcentrationScore(candidates);
        double evidenceTypeScore = evidenceTypeMatchScore(analysis, candidates);

        // 加权综合
        double overall =
                0.30 * dualChannelScore
              + 0.20 * marginScore
              + 0.25 * keywordScore
              + 0.15 * concentrationScore
              + 0.10 * evidenceTypeScore;

        // 决策
        RetrievalDecision decision;
        double confidence;
        List<String> missing = new ArrayList<>();
        if (dualChannelScore < 0.3) missing.add("single-channel hit (only " + channelsOf(candidates.get(0)) + ")");
        if (keywordScore < 0.3) missing.add("low keyword coverage");
        if (concentrationScore < 0.3) missing.add("scattered headings");

        if (evidenceTypeScore < 0.5) {
            // 证据类型不满足，强证据也降级到 EXPAND
            decision = RetrievalDecision.EXPAND_CONTEXT;
            confidence = 0.4 + 0.3 * overall;
        } else if (overall >= 0.55) {
            decision = RetrievalDecision.ACCEPT;
            confidence = 0.6 + 0.4 * Math.min(1.0, overall);
        } else if (overall >= 0.4) {
            decision = RetrievalDecision.EXPAND_CONTEXT;
            confidence = 0.4 + 0.3 * overall;
        } else {
            decision = RetrievalDecision.REWRITE_AND_RETRY;
            confidence = 0.2 + 0.3 * overall;
        }

        String reason = String.format(
                "overall=%.2f (dualCh=%.2f margin=%.2f kw=%.2f conc=%.2f evidence=%.2f); missing=%s",
                overall, dualChannelScore, marginScore, keywordScore, concentrationScore,
                evidenceTypeScore, missing);

        return new EvaluateResult(decision, confidence, reason, missing);
    }

    /**
     * 摘要类问题评估（agents.md §3 evaluateSummary + §10 阈值语义显式化）：
     *   - 不使用 keywordCoverageScore 作为核心指标（"这篇文章在说什么"本身没关键词）
     *   - 评分维度：candidateCount / summaryCoverage / headingCoverage / 同 postId 校验 / 文本非空
     *   - reason 显式包含 summaryCoverage / headingCoverage / candidateCount
     *   - minSummaryCoverage（默认 3）作为摘要合成"软门槛"：
     *       * 跨 post 污染、文本空、chunk 完全为 0 → 直接 REFUSE（硬错）
     *       * candidateCount < minSummaryCoverage → 仍 ACCEPT，但 confidence 降级 + 标 summary:below-coverage
     *         （下游 AnswerVerifier 仍可拒，但 trace 看得到"勉强放行"）
     *       * heading 多样性不够 → confidence 轻微扣分，不再硬拒
     */
    private EvaluateResult evaluateSummary(List<RagCandidate> candidates, QueryAnalysis analysis, QueryIntent intent) {
        int candidateCount = candidates.size();
        // heading 覆盖：distinct headingPath 数 / max distinct
        int distinctHeadings = (int) candidates.stream()
                .map(RagCandidate::headingPath)
                .filter(h -> h != null && !h.isBlank())
                .distinct()
                .count();
        // 同 postId 校验（agents.md §1 GRAPH_GLOBAL 禁止跨文章污染）
        boolean samePost = candidates.isEmpty()
                || candidates.stream().allMatch(c -> c.postId() == candidates.get(0).postId());
        // 文本非空（空集合视为"文本空"——和 candidateCount<1 一起在下面 REFUSE）
        boolean textOk = !candidates.isEmpty()
                && candidates.stream().allMatch(c -> c.text() != null && !c.text().isBlank());

        // summaryCoverage = chunk 数 / minSummaryCoverage，取 1.0 上限
        int minCov = Math.max(1, props.getQuality().getMinSummaryCoverage());
        double summaryCoverage = Math.min(1.0, (double) candidateCount / minCov);
        // headingCoverage = distinct heading 数 / max(candidateCount, minCov)
        double headingCoverage = Math.min(1.0, (double) distinctHeadings / Math.max(minCov, candidateCount));

        List<String> missing = new ArrayList<>();
        // === 硬错：必须 REFUSE 的三类（按优先级：zero candidates > cross-post > empty text）===
        // reason 必须包含具体原因标签，便于 trace 决策日志直接 grep 定位。
        // 优先级调整：candidateCount<1 必须最先拦，因为空集合时 textOk 也一定是 false（不能错打 empty chunk text），
        // 且 samePost 也无法判定（无候选可比较）。三类硬错之间顺序：no-candidates → cross-post → empty text。
        RetrievalDecision decision;
        double confidence;
        StringBuilder reasonTag = new StringBuilder();

        if (candidateCount < 1) {
            decision = RetrievalDecision.REFUSE;
            confidence = 0.0;
            missing.add("candidateCount<1");
            reasonTag.append("summary:in-post-empty");
        } else if (!samePost) {
            decision = RetrievalDecision.REFUSE;
            confidence = 0.0;
            missing.add("cross-post pollution");
            reasonTag.append("cross-post");
        } else if (!textOk) {
            decision = RetrievalDecision.REFUSE;
            confidence = 0.0;
            missing.add("empty chunk text");
            reasonTag.append("empty chunk text");
        } else {
            // === 软门槛：放行 + confidence 降级 ===
            decision = RetrievalDecision.ACCEPT;
            // 基础分：0.6 + 0.4 * summaryCoverage（coverage 不够时降到 0.6~1.0 之间）
            confidence = 0.6 + 0.4 * summaryCoverage;
            // candidateCount < minCov → confidence 再降（0.4 + 0.2 * candidateCount / minCov）
            if (candidateCount < minCov) {
                confidence = 0.4 + 0.2 * ((double) candidateCount / minCov);
                missing.add("candidateCount<" + minCov);
                reasonTag.append("summary:below-coverage");
            }
            // heading 多样性不足：confidence 轻微扣分（每缺 1 个 heading 扣 10%）
            if (distinctHeadings < 2) {
                confidence = confidence * (1 - 0.1 * (2 - distinctHeadings));
                missing.add("headingCoverage<2");
                if (reasonTag.length() == 0 || reasonTag.toString().equals("summary:below-coverage")) {
                    if (reasonTag.length() > 0) reasonTag.append("+");
                    reasonTag.append("summary:low-heading-diversity");
                } else {
                    reasonTag.append("+summary:low-heading-diversity");
                }
            }
            // 兜底：reasonTag 为空表示完全没打标签（强覆盖路径）
            if (reasonTag.length() == 0) {
                reasonTag.append("summary:ok");
            }
        }

        String reason = String.format(
                "[%s] candidateCount=%d summaryCoverage=%.2f headingCoverage=%.2f minSummaryCoverage=%d; reasonTag=%s; missing=%s",
                intent, candidateCount, summaryCoverage, headingCoverage, minCov, reasonTag, missing);

        return new EvaluateResult(decision, confidence, reason, missing);
    }

    // ============================================================
    // 向后兼容入口（老调用方 / 测试代码）
    // ============================================================

    /**
     * 老入口（向后兼容）：不传 question 和 analysis。
     */
    public RetrievalDecision evaluate(List<RagCandidate> candidates) {
        return evaluate(candidates, null, null).decision();
    }

    /**
     * 老入口（向后兼容）：不传 question，但传 analysis。
     */
    public EvaluateResult evaluate(List<RagCandidate> candidates, QueryAnalysis analysis) {
        return evaluate(candidates, null, analysis);
    }

    /**
     * 老入口（向后兼容）：不传 question 的简化版 evaluateAfterRetry。
     */
    public RetrievalDecision evaluateAfterRetry(List<RagCandidate> candidates) {
        return evaluateAfterRetry(candidates, null);
    }

    /**
     * evaluateAfterRetry 完整版（v3 推荐）：重试后已经不能再"扩展"——成本太高，
     * 直接二选一：够就 ACCEPT，不够就 REFUSE。
     */
    public RetrievalDecision evaluateAfterRetry(List<RagCandidate> candidates, String question) {
        EvaluateResult r = evaluate(candidates, question, null);
        return switch (r.decision()) {
            case ACCEPT -> RetrievalDecision.ACCEPT;
            case EXPAND_CONTEXT -> RetrievalDecision.ACCEPT;  // 重试后还一般就尽力答
            default -> RetrievalDecision.REFUSE;
        };
    }

    /**
     * 老版 evaluateRich：保留兼容，但综合判断走新 evaluate()。
     */
    public EvaluateResult evaluateRich(List<RagCandidate> candidates, QueryAnalysis analysis) {
        return evaluate(candidates, null, analysis);
    }

    // ============================================================
    // 各维度评分（私有）
    // ============================================================

    /** 维度1：top1 是否被多通道同时命中（vector + bm25 双路支持）。 */
    private static double dualChannelHitScore(List<RagCandidate> candidates) {
        if (candidates == null || candidates.isEmpty()) return 0.0;
        RagCandidate top = candidates.get(0);
        Set<String> channels = channelsOf(top);
        if (channels.size() >= 2) return 1.0;  // 双路命中
        if (channels.size() == 1) return 0.4; // 单路命中
        return 0.0;
    }

    /** 维度2：top1 与 top2 的 RRF 分数差距（差距大说明第一名很突出）。 */
    private static double top1Top2MarginScore(List<RagCandidate> candidates) {
        if (candidates == null || candidates.isEmpty()) return 0.0;
        double top1 = candidates.get(0).score();
        double top2 = candidates.size() > 1 ? candidates.get(1).score() : 0.0;
        double margin = top1 - top2;
        // RRF 分数通常 0~0.1 区间，margin 0.02 以上算"突出"
        return Math.min(1.0, margin / 0.05);
    }

    /**
     * 维度3：query 关键词在 top3 候选里的覆盖率（v3：真实用 question 切词计算）。
     *
     * 中文 2-gram + 英文/数字 token：
     *   - 把 question 按"非字母数字字符"切分成 token；
     *   - 中文 token（连续中文字符）按 2 字符滑窗展开；
     *   - 英文/数字 token 保持原样；
     *   - 过滤停用词（"的"/"了"/"是"/"在"等）+ 长度 < 2 的 token；
     *   - 命中率 = 在 top3 候选中任意一个 text 里出现的 token 数 / 总 token 数。
     *
     * 当 question 为 null（向后兼容场景）→ fallback 到 headingPath 集合多样性 proxy。
     */
    static double keywordCoverageScore(String question, List<RagCandidate> candidates) {
        if (candidates == null || candidates.isEmpty()) return 0.0;

        // Fallback：question 为空时退回 headingPath 集合多样性 proxy（保留 v2 老行为）
        if (question == null || question.isBlank()) {
            Set<String> headings = candidates.stream()
                    .limit(3)
                    .map(RagCandidate::headingPath)
                    .filter(h -> h != null && !h.isBlank())
                    .collect(Collectors.toSet());
            if (headings.isEmpty()) return 0.5;
            return Math.min(1.0, headings.size() / 3.0);
        }

        // 真路径：question → tokens
        List<String> tokens = tokenizeQuery(question);
        if (tokens.isEmpty()) return 0.5;

        // 构造 top3 候选的拼接字符串（去掉空白再 contains，匹配更快）
        StringBuilder sb = new StringBuilder();
        for (RagCandidate c : candidates.stream().limit(3).toList()) {
            if (c.text() != null) sb.append(c.text());
        }
        String corpus = sb.toString();

        int hit = 0;
        for (String t : tokens) {
            if (t == null || t.length() < 2) continue;
            if (corpus.contains(t)) hit++;
        }
        return Math.min(1.0, (double) hit / tokens.size());
    }

    /**
     * 中文按字符 2-gram 滑窗展开，英文/数字 token 保留原样。
     * 停用词直接过滤；纯单字符 token 过滤（中文 1-gram 噪声太大）。
     */
    private static List<String> tokenizeQuery(String q) {
        // 1) 粗切分：按"非字母数字 且 非中文"字符切
        String[] rawTokens = q.split("[\\s，。；、？！（）()【】\\[\\]\\.,;:!?\"']+");
        List<String> tokens = new ArrayList<>();
        Set<String> stop = STOP_WORDS;
        for (String raw : rawTokens) {
            if (raw == null) continue;
            String trimmed = raw.trim();
            if (trimmed.isEmpty()) continue;
            // 2) 判断是不是"纯中文"
            boolean allChinese = trimmed.codePoints().allMatch(cp ->
                    Character.UnicodeScript.of(cp) == Character.UnicodeScript.HAN);
            if (allChinese) {
                if (trimmed.length() < 2) continue;       // 单字过滤
                if (stop.contains(trimmed)) continue;       // 停用词过滤
                // 3) 滑窗 2-gram
                for (int i = 0; i < trimmed.length() - 1; i++) {
                    String g = trimmed.substring(i, i + 2);
                    if (!stop.contains(g)) tokens.add(g);
                }
            } else {
                // 英文/数字：保留原样，转小写
                String lower = trimmed.toLowerCase(Locale.ROOT);
                if (lower.length() < 2) continue;
                if (stop.contains(lower)) continue;
                tokens.add(lower);
            }
        }
        return tokens;
    }

    /** 中文常见停用词（高频功能词，不作为关键词）；扩展靠 yml 也行，先放代码里。 */
    private static final Set<String> STOP_WORDS = Set.of(
            "的", "了", "是", "在", "我", "你", "他", "她", "它", "们",
            "和", "与", "或", "但", "而", "为", "以", "把", "被", "从",
            "这", "那", "哪", "什么", "怎么", "如何", "为什么",
            "一个", "一些", "一下", "已经", "可以", "应该",
            "the", "a", "an", "is", "are", "was", "were", "be",
            "of", "to", "in", "on", "at", "for", "with", "by",
            "and", "or", "but", "not", "do", "does", "did", "how", "what", "why", "when", "where"
    );

    /** 维度4：top5 heading 集中度（越集中说明命中同一小节，分数越高）。 */
    private static double headingConcentrationScore(List<RagCandidate> candidates) {
        if (candidates == null || candidates.isEmpty()) return 0.0;
        Set<String> headings = candidates.stream()
                .limit(5)
                .map(RagCandidate::headingPath)
                .filter(h -> h != null && !h.isBlank())
                .collect(Collectors.toSet());
        // 5 个候选都在同一 heading → 1.0；分散到 5 个 → 0.2
        if (headings.isEmpty()) return 0.5;
        return Math.max(0.2, 1.0 - (headings.size() - 1) * 0.2);
    }

    /** 维度5：证据类型匹配（用户要 image/table 时是否有对应 sourceType）。 */
    private static double evidenceTypeMatchScore(QueryAnalysis analysis, List<RagCandidate> candidates) {
        if (analysis == null || candidates == null || candidates.isEmpty()) return 1.0;
        QueryIntent intent = analysis.getIntent();
        // SUMMARY / GRAPH_GLOBAL / TEXT_FACT 不强制证据类型
        if (intent != QueryIntent.IMAGE) return 1.0;
        // IMAGE intent: 看是否有 image-caption / table / code
        long matched = candidates.stream()
                .limit(5)
                .filter(c -> {
                    String st = c.sourceType();
                    return st != null && (st.contains("image") || st.contains("table") || st.contains("code"));
                })
                .count();
        if (matched == 0) {
            // 没匹配上要在 missing 里标（v3 增强：让 decision=EXPAND 有更明确 reason）
            // 这里通过返回 0 触发主入口的 evidenceTypeScore < 0.5 分支
        }
        return Math.min(1.0, matched / 2.0);  // 至少 2 个匹配才算满足
    }

    /** 读 candidate 的命中通道集合（从 HybridFusion 写入的 metadata.__channels）。 */
    @SuppressWarnings("unchecked")
    private static Set<String> channelsOf(RagCandidate c) {
        if (c == null || c.metadata() == null) return Set.of();
        Object ch = c.metadata().get(HybridFusion.META_CHANNELS);
        if (ch instanceof Collection<?> col) {
            Set<String> out = new LinkedHashSet<>();
            for (Object o : col) if (o != null) out.add(String.valueOf(o));
            return out;
        }
        // 兜底：读 __channel（老字段）
        Object single = c.metadata().get("__channel");
        if (single != null) return Set.of(String.valueOf(single));
        return Set.of();
    }

    public record EvaluateResult(
            RetrievalDecision decision,
            double confidence,
            String reason,
            List<String> missingAspects
    ) {}
}
