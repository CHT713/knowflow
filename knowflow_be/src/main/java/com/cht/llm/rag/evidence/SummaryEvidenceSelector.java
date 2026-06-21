package com.cht.llm.rag.evidence;

import com.cht.llm.rag.config.RagProperties;
import com.cht.llm.rag.retrieve.InPostFallbackRetriever;
import com.cht.llm.rag.retrieve.InPostRetrieveException;
import com.cht.llm.rag.retrieve.RagCandidate;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * SUMMARY / GRAPH_GLOBAL 类问题的证据选择器。
 *
 * ============================================================
 * 为什么单独抽出来（agents.md 原则 3 — 不堆 if-else）：
 *   "这篇文章在说什么 / 总结全文 / 概括这篇文章" 属于弱查询，
 *   不应该依赖 RRF 关键词命中作为证据源。
 *   SUMMARY 的默认证据源 = 同一 postId 下的全文 chunk 覆盖 + 预算裁剪。
 *
 * 抽成独立组件的好处：
 *   - InitialRetrievalStage 只做"按 intent 路由"，不再持有 inPost 选择策略
 *   - 后续如果要做"按 heading 重要性选 chunk"或"按字数权重采样"，只改 Selector
 *   - 可独立单元测试，不依赖 evidence pipeline
 *
 * 设计要点（v2，对齐 agents.md §2 + §11）：
 *   - 输入：postId + RagProperties（用 InPost.maxPerPost 拿上限；用 Summary.max-evidence-chunks
 *           + max-context-chars 拿 SUMMARY 专属预算）
 *   - 依赖：InPostFallbackRetriever（按 metadata.position 升序拉同篇 chunk）
 *   - 输出：SelectionResult（candidates + 可选 errorMessage）
 *     * 成功（包括"postId 真没索引 chunk"返回空列表）：errorMessage=null
 *     * 失败（ES 挂了 / 网络异常）：errorMessage=具体异常描述
 *     * 调用方（Stage）根据 errorMessage 决定 trace / REFUSE 路径
 *   - 空结果返回 errorMessage=null 的空 SelectionResult → 调用方走 REFUSE 路径
 *
 * 预算分层（agents.md §18）：
 *   - RagProperties.InPost.maxPerPost  拉取上限（"能拉多少"）
 *   - RagProperties.Summary.maxEvidenceChunks 选 chunk 上限（"选多少进 prompt"）
 *   - RagProperties.Summary.maxContextChars  累积字符上限（"别塞太多字"）
 *   三层独立，调用方按需传入；现在 select(postId) 重载用 Summary 默认预算。
 *
 * 不做的（明确边界）：
 *   - 不看 question 文本（不允许硬编码"AOP / Spring / 这篇文章在说什么"等关键词）
 *   - 不做评估（评估由 EvaluateStage 负责）
 *   - 不调 LLM（不绕过 evidence 直接生成）
 *   - 不写 trace（trace 由 InitialRetrievalStage 统一追加，保持单一职责）
 * ============================================================
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class SummaryEvidenceSelector {

    private final InPostFallbackRetriever inPostRetriever;
    private final RagProperties props;

    /**
     * 选 SUMMARY / GRAPH_GLOBAL 的证据（用 RagProperties 默认预算）。
     *
     * @param postId 文章 id
     * @return SelectionResult；candidates 可能为空（postId 无索引），errorMessage 区分"空" vs "错误"
     */
    public SelectionResult select(long postId) {
        int maxPerPost = props.getInPost().getMaxPerPost();
        return select(postId, maxPerPost);
    }

    /**
     * 选 SUMMARY / GRAPH_GLOBAL 的证据（保留旧签名，调用方可传 maxPerPost 覆盖默认）。
     *
     * @param postId 文章 id
     * @param maxPerPost 预算上限（来自 RagProperties.InPost.maxPerPost）
     * @return SelectionResult；candidates 可能为空（postId 无索引），errorMessage 区分"空" vs "错误"
     */
    public SelectionResult select(long postId, int maxPerPost) {
        List<RagCandidate> inPost;
        try {
            inPost = inPostRetriever.allInPost(postId);
        } catch (InPostRetrieveException e) {
            // ES 挂了 / 网络异常 — 升到 ERROR 级别（运维感知），但仍然返回 error SelectionResult
            log.error("[SummaryEvidenceSelector] allInPost failed for postId={}: {}",
                    postId, e.getMessage(), e);
            return SelectionResult.error("allInPost exception: " + e.getClass().getSimpleName());
        }
        if (inPost == null || inPost.isEmpty()) {
            return SelectionResult.ok(List.of());
        }
        // 1) 先按 chunk 数预算裁剪（heading 多样性优先 + 均匀补足）
        int maxChunks = Math.max(1, props.getSummary().getMaxEvidenceChunks());
        List<RagCandidate> byChunkBudget = trimByBudget(inPost, Math.min(maxPerPost, maxChunks));
        // 2) 再按累积字符预算裁剪（防止单个 chunk 文本巨大爆 prompt）
        int maxChars = Math.max(0, props.getSummary().getMaxContextChars());
        return SelectionResult.ok(trimByContextChars(byChunkBudget, maxChars));
    }

    /**
     * 按预算裁剪 inPost 候选：保留开头 1 个 + 中段按 heading 多样性采样 + 结尾 1 个。
     * 中段采样目标：覆盖多个 headingPath，避免摘要全是同一小节内容。
     *
     * 不可变语义：不修改入参列表，返回新列表。
     */
    static List<RagCandidate> trimByBudget(List<RagCandidate> inPost, int maxPerPost) {
        if (inPost == null || inPost.isEmpty()) return List.of();
        // 边界：maxPerPost == 1 只需开头一个 chunk；== 0 兜底也只返回开头
        if (maxPerPost <= 1) {
            return List.of(inPost.get(0));
        }
        if (inPost.size() <= maxPerPost) {
            // 数量已经够，全保留（注意：返回不可变副本，避免外部修改污染）
            return List.copyOf(inPost);
        }
        int n = inPost.size();
        // 用 LinkedHashSet 去重保序，记录已经入选的下标
        Set<Integer> pickedIdx = new LinkedHashSet<>();
        // 1) 开头
        pickedIdx.add(0);
        // 2) 中段预算（去掉开头和结尾占用的 2 个名额）
        int midBudget = Math.max(0, maxPerPost - 2);
        if (midBudget > 0) {
            // 中段按 headingPath 多样性采样：尽量选不同 headingPath 的 chunk
            sampleMiddleByHeading(inPost, pickedIdx, midBudget);
        }
        // 3) 结尾
        if (n > 1) pickedIdx.add(n - 1);

        // 按原顺序输出
        List<RagCandidate> out = new ArrayList<>(pickedIdx.size());
        for (int idx : pickedIdx) {
            if (idx >= 0 && idx < n) out.add(inPost.get(idx));
        }
        return List.copyOf(out);
    }

    /**
     * 按累积字符预算裁剪（agents.md §18）：
     *   已经在 chunk 数预算之内，再加一层"总文本长度"上限。
     *   实现：
     *     - 按原顺序累计 text() 长度；
     *     - 累计超过 maxChars 时从末尾往前剔除 chunk（保留开头，覆盖更广）；
     *     - 至少保留开头 + 结尾两个 chunk（防摘要只看前 N 个小节）；
     *     - maxChars <= 0 表示不限制，跳过裁剪。
     */
    static List<RagCandidate> trimByContextChars(List<RagCandidate> selected, int maxChars) {
        if (selected == null || selected.isEmpty() || maxChars <= 0) return selected;
        // 先算总字符
        int total = selected.stream()
                .mapToInt(c -> c.text() == null ? 0 : c.text().length())
                .sum();
        if (total <= maxChars) return selected;

        // 从末尾往前剔除，但保留结尾
        List<RagCandidate> working = new ArrayList<>(selected);
        while (working.size() > 2) {
            int sum = working.stream()
                    .mapToInt(c -> c.text() == null ? 0 : c.text().length())
                    .sum();
            if (sum <= maxChars) break;
            // 删掉倒数第二个（保留开头 + 结尾）
            working.remove(working.size() - 2);
        }
        return List.copyOf(working);
    }

    /**
     * 中段采样：尽量选不同 headingPath 的 chunk；同一个 heading 选 position 最靠前的。
     * 当 heading 数量不足时，按均匀位置补齐。
     */
    private static void sampleMiddleByHeading(List<RagCandidate> inPost,
                                              Set<Integer> pickedIdx,
                                              int midBudget) {
        int n = inPost.size();
        // 第一遍：按 headingPath 多样性采样（跳过首尾）
        Set<String> seenHeadings = new LinkedHashSet<>();
        for (int i = 1; i < n - 1 && pickedIdx.size() < midBudget + 1; i++) {
            RagCandidate c = inPost.get(i);
            String heading = c.headingPath();
            if (heading == null || heading.isBlank()) continue;
            // 同一个 heading 已经选过就跳过
            if (seenHeadings.contains(heading)) continue;
            seenHeadings.add(heading);
            pickedIdx.add(i);
        }
        // 第二遍：如果 heading 多样性还没填满 budget，按位置均匀补齐
        if (pickedIdx.size() < midBudget + 1) {
            int alreadyPicked = pickedIdx.size();
            int need = (midBudget + 1) - alreadyPicked;
            for (int k = 0; k < need; k++) {
                // 在 (1, n-1) 区间按 need 等距取位置
                int idx = 1 + (int) Math.round(((double) (n - 2) * (k + 1)) / (need + 1));
                if (idx <= 0 || idx >= n - 1) continue;
                if (pickedIdx.contains(idx)) continue;
                pickedIdx.add(idx);
            }
        }
    }
}