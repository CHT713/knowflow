package com.cht.llm.rag.chunk;

import com.cht.llm.rag.config.RagProperties;
import com.cht.llm.rag.model.RagChunk;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * MarkdownChunker 升级路径测试：
 *   - heading-window（默认 / 当前真实实现）：保持原行为；
 *   - structural：表格 / 代码块 / 图片 各成块 + heading 末尾加 [table] / [code] / [image-caption]；
 *   - structural-parent-child：额外产生 parent chunk。
 */
class MarkdownChunkerTest {

    @Test
    void headingWindowStrategy_keepsOriginalBehavior() {
        RagProperties props = new RagProperties();
        props.getChunk().setStrategy("heading-window");
        props.getChunk().setMinChars(20);   // 调小避免整段被过滤
        MarkdownChunker chunker = new MarkdownChunker(props);
        String md = "# A\n这是一段足够长的普通段落用来满足 minChars 阈值的占位文本。";
        List<RagChunk> chunks = chunker.chunk(1L, md);
        assertFalse(chunks.isEmpty());
        chunks.forEach(c -> assertFalse(c.headingPath().contains("[table]")));
        chunks.forEach(c -> assertFalse(c.headingPath().contains("[code]")));
        chunks.forEach(c -> assertFalse(c.headingPath().contains("[image-caption]")));
    }

    @Test
    void structuralStrategy_marksCodeBlockWithTag() {
        RagProperties props = new RagProperties();
        props.getChunk().setStrategy("structural");
        props.getChunk().setMinChars(20); // 调小避免整段被过滤
        MarkdownChunker chunker = new MarkdownChunker(props);
        String md = "# Section\n这是一段足够长的普通段落用来满足 minChars 阈值的占位文本，hashMap 解决冲突。\n```java\nSystem.out.println(\"hello world from a code block\");\n```\n结束段。";
        List<RagChunk> chunks = chunker.chunk(2L, md);
        assertTrue(chunks.stream().anyMatch(c -> c.headingPath().contains("[code]")),
                "代码块 chunk 的 headingPath 应包含 [code] 标记");
    }

    @Test
    void structuralStrategy_marksTableWithTag() {
        RagProperties props = new RagProperties();
        props.getChunk().setStrategy("structural");
        props.getChunk().setMinChars(20);
        MarkdownChunker chunker = new MarkdownChunker(props);
        String md = "# Section\n这是一段足够长的普通段落用来满足 minChars 阈值的占位文本。\n\n| a | b |\n|---|---|\n| 1 | 2 |\n| 3 | 4 |\n\n再一段足够长的普通段落用来满足 minChars 阈值的占位文本。";
        List<RagChunk> chunks = chunker.chunk(3L, md);
        assertTrue(chunks.stream().anyMatch(c -> c.headingPath().contains("[table]")),
                "表格 chunk 的 headingPath 应包含 [table] 标记");
    }

    @Test
    void structuralStrategy_marksImageWithTag() {
        RagProperties props = new RagProperties();
        props.getChunk().setStrategy("structural");
        props.getChunk().setMinChars(20);
        MarkdownChunker chunker = new MarkdownChunker(props);
        String md = "# Section\n这是一段足够长的普通段落用来满足 minChars 阈值的占位文本。\n\n![示意](https://example.com/x.png)\n\n后续这一段也要足够长以满足 minChars 阈值的占位文本。";
        List<RagChunk> chunks = chunker.chunk(4L, md);
        assertTrue(chunks.stream().anyMatch(c -> c.headingPath().contains("[image-caption]")),
                "图片 chunk 的 headingPath 应包含 [image-caption] 标记");
    }

    @Test
    void parentChildStrategy_generatesParentChunk() {
        RagProperties props = new RagProperties();
        props.getChunk().setStrategy("structural-parent-child");
        props.getChunk().setMaxChars(500);
        props.getChunk().setMinChars(20);
        MarkdownChunker chunker = new MarkdownChunker(props);
        String md = "# A\n第一段足够长的普通段落用来满足 minChars 阈值的占位文本。\n# B\n第二段足够长的普通段落用来满足 minChars 阈值的占位文本。\n# C\n第三段足够长的普通段落用来满足 minChars 阈值的占位文本。";
        List<RagChunk> chunks = chunker.chunk(5L, md);
        assertTrue(chunks.stream().anyMatch(c -> c.headingPath().startsWith("PARENT/")),
                "parent-child 模式应至少生成 1 个 PARENT/ chunk");
    }

    // ============================================================
    // agents.md 测试要求 §7：边界场景
    // ============================================================

    /**
     * 无标题长文：应退化为稳定字符滑窗（heading-window 模式）。
     * 不应返回空，不应抛异常，chunk 顺序应保持文章原顺序。
     */
    @Test
    void headingWindow_noHeadings_degradesToStableSlidingWindow() {
        RagProperties props = new RagProperties();
        props.getChunk().setStrategy("heading-window");
        props.getChunk().setMaxChars(100);
        props.getChunk().setOverlapChars(20);
        props.getChunk().setMinChars(20);
        MarkdownChunker chunker = new MarkdownChunker(props);
        // 800 字符纯文本，无任何 # 标题
        String body = "A".repeat(800);
        List<RagChunk> chunks = chunker.chunk(6L, body);

        assertFalse(chunks.isEmpty(), "无标题长文不应返回空列表");
        // 顺序：position 必须单调递增
        for (int i = 1; i < chunks.size(); i++) {
            assertTrue(chunks.get(i).position() > chunks.get(i - 1).position(),
                    "无标题场景下滑窗 position 必须单调递增");
        }
        // 全部 headingPath 应为空（无 heading）
        assertTrue(chunks.stream().allMatch(c -> c.headingPath() == null || c.headingPath().isBlank()),
                "无标题时 headingPath 应为空，不应乱造 heading");
        // 相邻 chunk 必须用 prev/next 链接
        if (chunks.size() >= 2) {
            assertEquals(chunks.get(0).chunkId(), chunks.get(1).prevChunkId(),
                    "相邻 chunk 必须有 prev 链接");
        }
    }

    /**
     * 深层 heading（####+）：agents.md §17 要求 heading 深度不超过 3 时归一化到最近 3 级主路径，
     * 避免 headingPath 层级爆炸。
     * 当前实现策略：只识别 # / ## / ###，####+ 不作为层级边界，应进入正文，不应造成 headingPath 爆炸。
     */
    @Test
    void headingWindow_deepHeading_doesNotExplodeHeadingPath() {
        RagProperties props = new RagProperties();
        props.getChunk().setStrategy("heading-window");
        props.getChunk().setMaxChars(800);
        props.getChunk().setMinChars(20);
        MarkdownChunker chunker = new MarkdownChunker(props);
        // #### 是第 4 级 heading（agents.md 默认策略不作为层级边界）
        String md = "# Top\n## Section\n### Sub\n#### Subsub\n"
                + "这是一段足够长的普通段落用来满足 minChars 阈值的占位文本。";
        List<RagChunk> chunks = chunker.chunk(7L, md);

        assertFalse(chunks.isEmpty());
        // headingPath 不应包含 4 个及以上层级
        for (RagChunk c : chunks) {
            String hp = c.headingPath() == null ? "" : c.headingPath();
            long slashes = hp.chars().filter(ch -> ch == '/').count();
            assertTrue(slashes <= 2,
                    "深层 heading 不应让 headingPath 层级爆炸（最多 3 级 → 2 个斜杠）。actual=" + hp);
        }
    }

    /**
     * 空 markdown：不抛异常，返回空列表。
     */
    @Test
    void headingWindow_emptyMarkdown_returnsEmpty() {
        RagProperties props = new RagProperties();
        MarkdownChunker chunker = new MarkdownChunker(props);
        assertTrue(chunker.chunk(8L, "").isEmpty());
        assertTrue(chunker.chunk(9L, null).isEmpty());
    }

    // ============================================================
    // agents.md §17：normalizeHeadingDepth（headingPath 截断到 3 级）
    // ============================================================

    /**
     * agents.md §17：heading 深度 > 3 时归一化到最近 3 级。
     */
    @Test
    void normalizeHeadingDepth_truncatesDeeperThanThree() {
        assertEquals("A/B/C", MarkdownChunker.normalizeHeadingDepth("A/B/C", 3));
        assertEquals("A/B/C", MarkdownChunker.normalizeHeadingDepth("A/B/C/D", 3));
        assertEquals("A/B/C", MarkdownChunker.normalizeHeadingDepth("A/B/C/D/E/F", 3));
    }

    /**
     * 不足 3 级：原样保留。
     */
    @Test
    void normalizeHeadingDepth_keepsShallowHeading() {
        assertEquals("A", MarkdownChunker.normalizeHeadingDepth("A", 3));
        assertEquals("A/B", MarkdownChunker.normalizeHeadingDepth("A/B", 3));
        assertEquals("A/B/C", MarkdownChunker.normalizeHeadingDepth("A/B/C", 3));
    }

    /**
     * null / 空 / maxDepth<=0：原样保留（不抛异常）。
     */
    @Test
    void normalizeHeadingDepth_nullOrBlankOrZeroDepth_returnsAsIs() {
        assertNull(MarkdownChunker.normalizeHeadingDepth(null, 3));
        assertEquals("", MarkdownChunker.normalizeHeadingDepth("", 3));
        assertEquals("A/B/C/D", MarkdownChunker.normalizeHeadingDepth("A/B/C/D", 0));
    }
}
