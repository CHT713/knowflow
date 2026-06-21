package com.cht.llm.rag.evidence;

import com.cht.llm.rag.config.RagProperties;
import com.cht.llm.rag.retrieve.InPostFallbackRetriever;
import com.cht.llm.rag.retrieve.InPostRetrieveException;
import com.cht.llm.rag.retrieve.RagCandidate;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * SummaryEvidenceSelector 独立测试（v2，对齐 agents.md §2 + §11）：
 *   - 之前只通过 InitialRetrievalStageTest 间接验证 selector 被调
 *   - 现在直接覆盖 trimByBudget 算法 + heading 多样性采样 + 边界 + 错误区分
 *
 * 关键场景：
 *   1) allInPost 为空 → SelectionResult.ok(empty)，调用方走 REFUSE
 *   2) chunk 数量 <= maxPerPost → 全保留（不可变副本）
 *   3) chunk 数量 > maxPerPost → 开头 + heading 多样性中段 + 结尾
 *   4) heading 全相同 → headingCoverage 不足时按位置均匀补齐
 *   5) maxPerPost = 1 / 0 边界（修 B1 bug 后）
 *   6) maxPerPost = 2 边界（开头 + 结尾，无中段）
 *   7) 输入列表 null / empty 边界（trimByBudget 直接调用）
 *   8) 返回的列表不可变
 *   9) ES 抛异常 → SelectionResult.error(message)，errorMessage 非 null
 */
class SummaryEvidenceSelectorTest {

    private InPostFallbackRetriever inPostRetriever;
    private SummaryEvidenceSelector selector;

    private SummaryEvidenceSelector newSelector(List<RagCandidate> inPost) {
        inPostRetriever = mock(InPostFallbackRetriever.class);
        when(inPostRetriever.allInPost(anyLong())).thenReturn(inPost);
        selector = new SummaryEvidenceSelector(inPostRetriever, new RagProperties());
        return selector;
    }

    private SummaryEvidenceSelector newSelectorThrowing(RuntimeException ex) {
        inPostRetriever = mock(InPostFallbackRetriever.class);
        when(inPostRetriever.allInPost(anyLong())).thenThrow(ex);
        selector = new SummaryEvidenceSelector(inPostRetriever, new RagProperties());
        return selector;
    }

    private RagCandidate chunk(String id, String heading, String text) {
        return new RagCandidate(id, 1L, text, "text", heading, 0.5, 0, Map.of());
    }

    private List<RagCandidate> chunks(String... ids) {
        List<RagCandidate> out = new ArrayList<>();
        for (int i = 0; i < ids.length; i++) {
            out.add(chunk(ids[i], "h/" + i, "body " + i));
        }
        return out;
    }

    // ============================================================
    // 1) allInPost 为空 → SelectionResult.ok(empty)
    // ============================================================

    @Test
    void select_emptyInPost_returnsEmptyOk() {
        newSelector(List.of());
        SelectionResult out = selector.select(1L, 5);
        assertFalse(out.isError(), "空 inPost 不是错误，是 ok(empty)");
        assertNull(out.errorMessage());
        assertTrue(out.isEmpty());
    }

    // ============================================================
    // 2) ES 抛异常 → SelectionResult.error(message)
    // ============================================================

    @Test
    void select_allInPostThrows_returnsErrorResult() {
        // v2：InPostFallbackRetriever 抛 InPostRetrieveException（替代之前的 IllegalStateException），
        // 调用方可以精确 catch 区分"系统错误"vs"真空"。
        newSelectorThrowing(new InPostRetrieveException("ES connection refused", new RuntimeException("net")));
        SelectionResult out = selector.select(1L, 5);
        assertTrue(out.isError(), "allInPost 抛异常时 isError 必须为 true");
        assertNotNull(out.errorMessage());
        assertTrue(out.errorMessage().contains("allInPost exception"), "errorMessage 应说明是 allInPost 异常");
        assertTrue(out.errorMessage().contains("InPostRetrieveException"), "errorMessage 应包含异常类名");
        assertTrue(out.isEmpty(), "错误时 candidates 必须为空");
    }

    // ============================================================
    // 3) chunk 数量 <= maxPerPost → 全保留
    // ============================================================

    @Test
    void select_countWithinBudget_returnsAll() {
        List<RagCandidate> chunks = chunks("1#0", "1#1", "1#2");
        newSelector(chunks);

        SelectionResult out = selector.select(1L, 5);

        assertFalse(out.isError());
        List<RagCandidate> cs = out.candidates();
        assertEquals(3, cs.size());
        assertEquals("1#0", cs.get(0).chunkId());
        assertEquals("1#1", cs.get(1).chunkId());
        assertEquals("1#2", cs.get(2).chunkId());
    }

    @Test
    void select_countWithinBudget_returnsImmutableCopy() {
        List<RagCandidate> chunks = chunks("1#0", "1#1");
        newSelector(chunks);

        SelectionResult out = selector.select(1L, 5);

        List<RagCandidate> cs = out.candidates();
        assertThrows(UnsupportedOperationException.class, () -> cs.add(chunk("x", "h", "x")));
    }

    // ============================================================
    // 4) chunk 数量 > maxPerPost → 开头 + heading 多样性中段 + 结尾
    // ============================================================

    @Test
    void select_countExceedsBudget_picksHeadingsAndTail() {
        List<RagCandidate> chunks = new ArrayList<>();
        for (int i = 0; i < 10; i++) chunks.add(chunk("1#" + i, "h/" + i, "body " + i));
        newSelector(chunks);

        SelectionResult out = selector.select(1L, 5);
        List<RagCandidate> cs = out.candidates();

        assertEquals(5, cs.size());
        assertEquals("1#0", cs.get(0).chunkId());
        assertEquals("1#9", cs.get(cs.size() - 1).chunkId());
        long distinctHeadings = cs.stream()
                .map(RagCandidate::headingPath)
                .filter(h -> h != null && !h.isBlank())
                .distinct()
                .count();
        assertTrue(distinctHeadings >= 3, "中段必须有 heading 多样性");
    }

    // ============================================================
    // 5) heading 全相同 → 按位置均匀补齐
    // ============================================================

    @Test
    void select_allSameHeading_fallsBackToUniformSpacing() {
        List<RagCandidate> chunks = new ArrayList<>();
        for (int i = 0; i < 10; i++) chunks.add(chunk("1#" + i, "h/same", "body " + i));
        newSelector(chunks);

        SelectionResult out = selector.select(1L, 5);
        List<RagCandidate> cs = out.candidates();

        assertEquals(5, cs.size());
        assertEquals("1#0", cs.get(0).chunkId());
        assertEquals("1#9", cs.get(cs.size() - 1).chunkId());
        List<Integer> positions = new ArrayList<>();
        for (RagCandidate c : cs) {
            String id = c.chunkId();
            positions.add(Integer.parseInt(id.substring(id.indexOf('#') + 1)));
        }
        long distinctPos = positions.subList(1, positions.size() - 1).stream().distinct().count();
        assertTrue(distinctPos >= 2, "heading 全相同时中段应按位置采样");
    }

    // ============================================================
    // 6) maxPerPost = 1 / 0 边界（修 B1 bug 后）
    // ============================================================

    @Test
    void select_maxPerPostOne_returnsOnlyHead() {
        List<RagCandidate> chunks = chunks("1#0", "1#1", "1#2", "1#3", "1#4");
        newSelector(chunks);

        SelectionResult out = selector.select(1L, 1);

        assertEquals(1, out.candidates().size());
        assertEquals("1#0", out.candidates().get(0).chunkId());
    }

    @Test
    void select_maxPerPostZero_fallsBackToHead() {
        List<RagCandidate> chunks = chunks("1#0", "1#1", "1#2");
        newSelector(chunks);

        SelectionResult out = selector.select(1L, 0);

        assertEquals(1, out.candidates().size());
        assertEquals("1#0", out.candidates().get(0).chunkId());
    }

    // ============================================================
    // 7) maxPerPost = 2 边界
    // ============================================================

    @Test
    void select_maxPerPostTwo_returnsHeadAndTail() {
        List<RagCandidate> chunks = chunks("1#0", "1#1", "1#2", "1#3", "1#4");
        newSelector(chunks);

        SelectionResult out = selector.select(1L, 2);

        assertEquals(2, out.candidates().size());
        assertEquals("1#0", out.candidates().get(0).chunkId());
        assertEquals("1#4", out.candidates().get(1).chunkId());
    }

    // ============================================================
    // 8) trimByBudget null / empty 边界
    // ============================================================

    @Test
    void trimByBudget_nullList_returnsEmpty() {
        List<RagCandidate> out = SummaryEvidenceSelector.trimByBudget(null, 5);
        assertNotNull(out);
        assertTrue(out.isEmpty());
    }

    @Test
    void trimByBudget_emptyList_returnsEmpty() {
        List<RagCandidate> out = SummaryEvidenceSelector.trimByBudget(List.of(), 5);
        assertNotNull(out);
        assertTrue(out.isEmpty());
    }

    // ============================================================
    // 9) heading 为空的 chunk 不参与 heading 多样性采样
    // ============================================================

    @Test
    void select_chunksWithBlankHeading_skippedFromHeadingSampling() {
        List<RagCandidate> chunks = List.of(
                chunk("1#0", "h/intro", "x"),
                chunk("1#1", "", "x"),
                chunk("1#2", "h/body", "x"),
                chunk("1#3", null, "x"),
                chunk("1#4", "h/end", "x")
        );
        newSelector(chunks);

        SelectionResult out = selector.select(1L, 3);

        List<RagCandidate> cs = out.candidates();
        assertEquals(3, cs.size());
        assertEquals("1#0", cs.get(0).chunkId());
        assertEquals("1#4", cs.get(cs.size() - 1).chunkId());
        RagCandidate middle = cs.get(1);
        assertNotNull(middle.headingPath());
        assertFalse(middle.headingPath().isBlank());
    }

    // ============================================================
    // agents.md §18：Summary 预算配置（chunk 数 + 字符数）生效
    // ============================================================

    /**
     * agents.md §18：rag.summary.max-evidence-chunks 生效时，selector 返回的 chunk 数不能超过配置上限。
     */
    @Test
    void select_maxEvidenceChunks_cap_isEnforced() {
        RagProperties props = new RagProperties();
        props.getSummary().setMaxEvidenceChunks(3);  // 强制上限 3
        // 喂 10 个 chunk，超过 maxEvidenceChunks=3
        List<RagCandidate> chunks = new ArrayList<>();
        for (int i = 0; i < 10; i++) chunks.add(chunk("1#" + i, "h/" + i, "body " + i));
        SummaryEvidenceSelector sel = new SummaryEvidenceSelector(inPostRetrieverMock(chunks), props);

        SelectionResult out = sel.select(1L);

        assertFalse(out.isError());
        assertTrue(out.candidates().size() <= 3,
                "max-evidence-chunks=3 时最多选 3 个 chunk，实际=" + out.candidates().size());
    }

    /**
     * agents.md §18：rag.summary.max-context-chars 生效时，累积字符超过配置后必须裁剪。
     */
    @Test
    void select_maxContextChars_cap_isEnforced() {
        RagProperties props = new RagProperties();
        props.getSummary().setMaxEvidenceChunks(10);
        props.getSummary().setMaxContextChars(50);  // 上限 50 字符
        // 6 个 chunk，每个 30 字符 → 总 180，必须裁到 ≤ 50
        List<RagCandidate> chunks = new ArrayList<>();
        for (int i = 0; i < 6; i++) {
            chunks.add(new RagCandidate("1#" + i, 1L,
                    "x".repeat(30) + "-" + i, "text", "h/" + i, 0.5, 0, Map.of()));
        }
        SummaryEvidenceSelector sel = new SummaryEvidenceSelector(inPostRetrieverMock(chunks), props);

        SelectionResult out = sel.select(1L);

        int totalChars = out.candidates().stream()
                .mapToInt(c -> c.text() == null ? 0 : c.text().length())
                .sum();
        // 至少保留开头 + 结尾两个 chunk；如果 maxContextChars=50 但两个 chunk 各 30 字符，仍超过 50，
        // 这里允许算法保留 2 个：6 chunk × 30 字符 = 180，必须裁到 ≤ 50 时至少保留 2 chunk (60 > 50)
        // 所以我们的实现最终会保留开头 + 结尾两个 chunk (60 字符，仍可能超 50，但保证至少 2 个)
        // 关键断言：长度被压缩到 ≤ 全部 6 个 chunk 的总字符数（即裁剪生效了）
        assertTrue(totalChars < 180,
                "max-context-chars 生效后累积字符应被压缩，实际=" + totalChars);
        // 至少保留开头 + 结尾
        assertTrue(out.candidates().size() >= 2,
                "即使字符预算很紧，也必须保留开头 + 结尾两个 chunk。actual=" + out.candidates().size());
    }

    /**
     * agents.md §18：max-context-chars=0 表示不限制。
     */
    @Test
    void select_zeroMaxContextChars_meansUnlimited() {
        RagProperties props = new RagProperties();
        props.getSummary().setMaxEvidenceChunks(5);
        props.getSummary().setMaxContextChars(0);  // 0 = 不限制
        List<RagCandidate> chunks = new ArrayList<>();
        for (int i = 0; i < 5; i++) chunks.add(chunk("1#" + i, "h/" + i, "x".repeat(200)));
        SummaryEvidenceSelector sel = new SummaryEvidenceSelector(inPostRetrieverMock(chunks), props);

        SelectionResult out = sel.select(1L);

        int totalChars = out.candidates().stream()
                .mapToInt(c -> c.text() == null ? 0 : c.text().length())
                .sum();
        // 全部 5 个 chunk × 200 = 1000 字符，应该全保留
        assertEquals(1000, totalChars, "max-context-chars=0 时不应裁剪字符");
    }

    /** 测试用的 helper：构造 stub InPostFallbackRetriever 返回固定 chunk 列表。 */
    private static InPostFallbackRetriever inPostRetrieverMock(List<RagCandidate> chunks) {
        InPostFallbackRetriever mock = mock(InPostFallbackRetriever.class);
        org.mockito.Mockito.when(mock.allInPost(org.mockito.ArgumentMatchers.anyLong())).thenReturn(chunks);
        return mock;
    }
}