package com.cht.llm.rag.memory;

import com.cht.llm.LlmProviderRouter;
import com.cht.llm.rag.config.RagProperties;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class RagPostSummaryServiceTest {

    @Test
    void skipsRefreshWhenContentFingerprintIsUnchanged() {
        RagPostSummaryMapper mapper = mock(RagPostSummaryMapper.class);
        RagPostSummary existing = new RagPostSummary();
        existing.setPostId(1L);
        existing.setContentSha256("same-sha");
        existing.setSummaryType("document");
        existing.setSummary("old summary");
        when(mapper.findDocumentSummary(1L)).thenReturn(existing);
        RagPostSummaryService service = new RagPostSummaryService(mapper, new RagProperties(), null);

        int changed = service.refreshDocumentSummary(1L, "same-sha", "HashMap", "New article body");

        assertEquals(0, changed);
        verify(mapper, never()).upsert(any());
    }

    @Test
    void documentSummaryIsUpToDateOnlyWhenExistingFingerprintMatches() {
        RagPostSummaryMapper mapper = mock(RagPostSummaryMapper.class);
        RagPostSummary existing = new RagPostSummary();
        existing.setPostId(1L);
        existing.setContentSha256("sha-1");
        when(mapper.findDocumentSummary(1L)).thenReturn(existing);
        RagPostSummaryService service = new RagPostSummaryService(mapper, new RagProperties(), null);

        assertEquals(true, service.isDocumentSummaryUpToDate(1L, "sha-1"));
        assertEquals(false, service.isDocumentSummaryUpToDate(1L, "sha-2"));
    }

    @Test
    void rewritesDocumentSummaryWhenFingerprintChanges() {
        RagPostSummaryMapper mapper = mock(RagPostSummaryMapper.class);
        RagPostSummary existing = new RagPostSummary();
        existing.setPostId(1L);
        existing.setContentSha256("old-sha");
        existing.setSummaryType("document");
        existing.setSummary("old summary");
        when(mapper.findDocumentSummary(1L)).thenReturn(existing);
        RagPostSummaryService service = new RagPostSummaryService(mapper, new RagProperties(), null);

        int changed = service.refreshDocumentSummary(
                1L,
                "new-sha",
                "HashMap",
                "# HashMap\n\nImportant first paragraph about collision handling.\n\nMore details follow.");

        ArgumentCaptor<RagPostSummary> captor = ArgumentCaptor.forClass(RagPostSummary.class);
        assertEquals(1, changed);
        verify(mapper).deleteByPostIdAndType(1L, "document");
        verify(mapper).upsert(captor.capture());
        assertEquals("document", captor.getValue().getSummaryType());
        assertEquals("new-sha", captor.getValue().getContentSha256());
        assertTrue(captor.getValue().getSummary().contains("Important first paragraph"));
    }

    // ============================================================
    // agents.md 测试要求 §6：extractive-v1 摘要生成行为
    // ============================================================

    /**
     * agents.md §15：extractive-v1 = 标题 + 前 6 行有效文本。
     * 验证：摘要以标题开头，包含 Markdown 标题符号剥离后的正文行。
     */
    @Test
    void extractiveSummary_titlePlusFirstSixMeaningfulLines() {
        RagPostSummaryMapper mapper = mock(RagPostSummaryMapper.class);
        when(mapper.findDocumentSummary(1L)).thenReturn(null);
        RagPostSummaryService service = new RagPostSummaryService(mapper, new RagProperties(), null);

        // 7 行有效正文，标题以 # 开头（应剥离），含 1 行分隔线（应过滤）
        String md = "# HashMap 解决冲突\n"
                + "第一段：拉链法。\n"
                + "第二段：红黑树优化。\n"
                + "---\n"                            // 分隔线 → 过滤
                + "第三段：扩容机制。\n"
                + "## 子标题\n"                      // ## 子标题 → 剥离符号
                + "第四段：负载因子。\n"
                + "第五段：树化阈值。\n"
                + "第六段：退化条件。\n"
                + "第七段：不应进入。\n";

        service.refreshDocumentSummary(1L, "fp-1", "HashMap 解决冲突", md);

        ArgumentCaptor<RagPostSummary> captor = ArgumentCaptor.forClass(RagPostSummary.class);
        verify(mapper).upsert(captor.capture());
        String summary = captor.getValue().getSummary();
        assertTrue(summary.startsWith("HashMap 解决冲突:"),
                "摘要必须以标题开头，实际=" + summary);
        // 不应包含超过 6 行内容
        assertFalse(summary.contains("不应进入"),
                "摘要不应取第 7 行（extractive-v1 仅取前 6 行有效文本），实际=" + summary);
        // 不应包含 # 符号
        assertFalse(summary.contains("##"),
                "Markdown 标题符号应被剥离，实际=" + summary);
        // 不应包含 --- 分隔线
        assertFalse(summary.contains("---"),
                "分隔线应被过滤，实际=" + summary);
        assertEquals("extractive-v1", captor.getValue().getModelName(),
                "必须标记为 extractive-v1，方便未来 document_llm 摘要失败时回退");
    }

    /**
     * agents.md 测试要求 §6：空正文不生成摘要，changed == 0。
     */
    @Test
    void refreshDocumentSummary_emptyMarkdown_doesNothing() {
        RagPostSummaryMapper mapper = mock(RagPostSummaryMapper.class);
        RagPostSummaryService service = new RagPostSummaryService(mapper, new RagProperties(), null);

        int changedEmpty = service.refreshDocumentSummary(1L, "fp", "Title", "");
        int changedBlank = service.refreshDocumentSummary(2L, "fp", "Title", "   \n\n  ");
        int changedNull = service.refreshDocumentSummary(3L, "fp", "Title", null);

        assertEquals(0, changedEmpty);
        assertEquals(0, changedBlank);
        assertEquals(0, changedNull);
        verify(mapper, never()).upsert(any());
    }

    /**
     * agents.md §15：未来 document_llm 摘要失败时能回退 document 摘要。
     * 当前实现只生成 document 摘要；此处验证：当 document 摘要已存在时，不会被空 LLM 覆盖。
     * 完整 LLM 路径留待规划实现。
     */
    @Test
    void documentSummaryAlreadyExists_keepsItWhenNoMarkdownProvided() {
        RagPostSummaryMapper mapper = mock(RagPostSummaryMapper.class);
        RagPostSummary existing = new RagPostSummary();
        existing.setPostId(1L);
        existing.setContentSha256("any");
        existing.setSummaryType("document");
        existing.setSummary("previous summary");
        existing.setModelName("extractive-v1");
        when(mapper.findDocumentSummary(1L)).thenReturn(existing);

        RagPostSummaryService service = new RagPostSummaryService(mapper, new RagProperties(), null);
        // 空 markdown → 不动 mapper
        int changed = service.refreshDocumentSummary(1L, "any", "Title", "");

        assertEquals(0, changed);
        verify(mapper, never()).upsert(any());
    }
}
