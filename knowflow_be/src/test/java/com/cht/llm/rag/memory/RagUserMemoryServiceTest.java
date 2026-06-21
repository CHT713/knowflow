package com.cht.llm.rag.memory;

import com.cht.knowpost.id.SnowflakeIdGenerator;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Memory 层三类触发器测试：
 *   - preference
 *   - profile_fact（必须显式 trigger）
 *   - instruction
 *   - 无 trigger 时不存
 *   - recentMemoryTextsByType 转发
 *   - 旧 recentMemoryTexts 已 deprecated 但仍可用
 */
class RagUserMemoryServiceTest {

    private RagMemoryMapper mapper;
    private SnowflakeIdGenerator idGenerator;
    private RagUserMemoryService service;

    @BeforeEach
    void setup() {
        mapper = mock(RagMemoryMapper.class);
        idGenerator = mock(SnowflakeIdGenerator.class);
        when(idGenerator.nextId()).thenReturn(1001L);
        service = new RagUserMemoryService(mapper, idGenerator);
    }

    // ===== preference =====

    @Test
    void preference_wishToBeConcise_storesPreference() {
        service.extractUserMemory(7L, 99L, 10L, "我喜欢简洁回答");
        RagUserMemory saved = captureSingleStored();
        assertEquals("preference", saved.getMemoryType());
        assertNotNull(saved.getKey());
        assertNotNull(saved.getValue());
        assertEquals("answer_style", saved.getKey());
        assertEquals("简洁", saved.getValue());
    }

    @Test
    void preference_chineseLanguage_storesPreference() {
        service.extractUserMemory(7L, 99L, 10L, "请用中文回复我");
        RagUserMemory saved = captureSingleStored();
        assertEquals("preference", saved.getMemoryType());
        assertEquals("language", saved.getKey());
        assertEquals("中文", saved.getValue());
    }

    // ===== profile_fact（必须显式 trigger） =====

    @Test
    void profileFact_explicitRememberName_storesProfileFact() {
        service.extractUserMemory(7L, 99L, 10L, "记住：我叫小王");
        RagUserMemory saved = captureSingleStored();
        assertEquals("profile_fact", saved.getMemoryType());
        assertEquals("name", saved.getKey());
        assertEquals("小王", saved.getValue());
    }

    @Test
    void profileFact_rememberEnglish_storesProfileFact() {
        service.extractUserMemory(7L, 99L, 10L, "please remember I am a backend engineer");
        RagUserMemory saved = captureSingleStored();
        assertEquals("profile_fact", saved.getMemoryType());
    }

    @Test
    void profileFact_bareName_withoutRemember_doesNotStoreProfileFact() {
        // 没有 "记住/remember" 触发器，profile_fact 不应落库
        // "我叫小王" 单独出现没有显式 trigger，不应存 profile_fact
        service.extractUserMemory(7L, 99L, 10L, "我叫小王");
        verify(mapper, never()).insertUserMemory(any());
    }

    // ===== instruction =====

    @Test
    void instruction_useMarkdown_storesInstruction() {
        service.extractUserMemory(7L, 99L, 10L, "以后请用 markdown");
        RagUserMemory saved = captureSingleStored();
        assertEquals("instruction", saved.getMemoryType());
        assertEquals("format", saved.getKey());
        assertEquals("markdown", saved.getValue());
    }

    @Test
    void instruction_useTable_storesInstruction() {
        service.extractUserMemory(7L, 99L, 10L, "之后请用表格回答");
        RagUserMemory saved = captureSingleStored();
        assertEquals("instruction", saved.getMemoryType());
        assertEquals("format", saved.getKey());
    }

    // ===== 无 trigger =====

    @Test
    void normalQuestion_withoutAnyTrigger_doesNotStore() {
        service.extractUserMemory(7L, 99L, 10L, "HashMap 怎么解决冲突？");
        verify(mapper, never()).insertUserMemory(any());
    }

    @Test
    void nullQuestion_doesNotStore() {
        service.extractUserMemory(7L, 99L, 10L, null);
        verify(mapper, never()).insertUserMemory(any());
    }

    // ===== 旧 recentMemoryTexts 转发 =====

    @Test
    void deprecatedRecentMemoryTexts_delegatesToByTypeWithPreference() {
        when(mapper.listRecentUserMemoriesByType(eq(7L), eq("preference"), eq(5)))
                .thenReturn(List.of(mem("preference", "answer_style", "简洁")));
        List<String> out = service.recentMemoryTexts(7L, 5);
        assertEquals(List.of("answer_style:简洁"), out);
    }

    @Test
    void recentMemoryTextsByType_returnsContentOnly() {
        when(mapper.listRecentUserMemoriesByType(eq(7L), eq("profile_fact"), eq(3)))
                .thenReturn(List.of(
                        mem("profile_fact", "name", "小王"),
                        mem("profile_fact", "school", "同济")));
        List<String> out = service.recentMemoryTextsByType(7L, "profile_fact", 3);
        assertEquals(List.of("name:小王", "school:同济"), out);
    }

    @Test
    void recentMemoryTextsByType_nullType_returnsEmpty() {
        List<String> out = service.recentMemoryTextsByType(7L, null, 5);
        assertEquals(List.of(), out);
        verify(mapper, never()).listRecentUserMemoriesByType(anyLong(), anyString(), anyInt());
    }

    // ===== helpers =====

    private RagUserMemory captureSingleStored() {
        ArgumentCaptor<RagUserMemory> captor = ArgumentCaptor.forClass(RagUserMemory.class);
        verify(mapper).insertUserMemory(captor.capture());
        RagUserMemory saved = captor.getValue();
        assertNotNull(saved);
        assertEquals(1001L, saved.getId());
        assertEquals(7L, saved.getUserId());
        assertEquals(99L, saved.getSourceConversationId());
        assertEquals(10L, saved.getSourceMessageId());
        return saved;
    }

    private static RagUserMemory mem(String type, String key, String value) {
        RagUserMemory m = new RagUserMemory();
        m.setMemoryType(type);
        m.setKey(key);
        m.setValue(value);
        m.setContent(key + ":" + value);
        return m;
    }
}