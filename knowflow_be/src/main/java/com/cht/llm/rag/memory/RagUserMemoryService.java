package com.cht.llm.rag.memory;

import com.cht.knowpost.id.SnowflakeIdGenerator;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.util.List;

@Service
@RequiredArgsConstructor
public class RagUserMemoryService {

    public static final String TYPE_PREFERENCE = "preference";
    public static final String TYPE_PROFILE_FACT = "profile_fact";
    public static final String TYPE_INSTRUCTION = "instruction";

    private final RagMemoryMapper mapper;
    private final SnowflakeIdGenerator idGenerator;

    /**
     * @deprecated 该方法只识别 preference 类型且不做 key/value 结构化。
     *             请使用 {@link #extractUserMemory(long, long, long, String)}。
     */
    @Deprecated
    public List<String> recentMemoryTexts(long userId, int limit) {
        return recentMemoryTextsByType(userId, TYPE_PREFERENCE, limit);
    }

    public List<String> recentMemoryTextsByType(long userId, String type, int limit) {
        if (type == null || type.isBlank()) {
            return List.of();
        }
        return mapper.listRecentUserMemoriesByType(userId, type, Math.max(1, limit)).stream()
                .map(RagUserMemory::getContent)
                .filter(text -> text != null && !text.isBlank())
                .toList();
    }

    /**
     * @deprecated 单类型、单字段；请使用 {@link #extractUserMemory(long, long, long, String)}。
     */
    @Deprecated
    public void extractAndStoreExplicitMemory(long userId,
                                              long conversationId,
                                              long sourceMessageId,
                                              String userQuestion) {
        extractUserMemory(userId, conversationId, sourceMessageId, userQuestion);
    }

    /**
     * 主线方法：识别三类记忆并写入。
     * <ul>
     *   <li>preference    — "我喜欢 / 我希望 / 偏好 / 用中文 / 简洁"</li>
     *   <li>profile_fact  — 必须显式 "记住 / remember / 记一下" 触发，后跟 "我叫/我是/我在/我的 + 名词"</li>
     *   <li>instruction   — "以后 / 之后 / 请 / please" 触发，含动作意图</li>
     * </ul>
     * 没命中任何触发器 → 不存。
     */
    public void extractUserMemory(long userId,
                                  long conversationId,
                                  long sourceMessageId,
                                  String userQuestion) {
        if (userQuestion == null || userQuestion.isBlank()) {
            return;
        }
        String q = userQuestion.trim();
        String lower = q.toLowerCase();

        // 1) profile_fact：必须显式 trigger
        if (q.contains("记住") || q.contains("记一下") || lower.contains("remember")) {
            Extracted fact = extractProfileFact(q);
            if (fact != null) {
                store(userId, conversationId, sourceMessageId,
                        TYPE_PROFILE_FACT, fact.key, fact.value, 0.9);
                return;
            }
        }

        // 2) preference：偏好类语言
        if (q.contains("我喜欢") || q.contains("我希望") || q.contains("偏好")
                || q.contains("用中文") || q.contains("简洁")) {
            Extracted pref = extractPreferenceKeyValue(q);
            if (pref != null) {
                store(userId, conversationId, sourceMessageId,
                        TYPE_PREFERENCE, pref.key, pref.value, 0.7);
                return;
            }
        }

        // 3) instruction：未来指令
        if (q.contains("以后") || q.contains("之后") || q.contains("请") || lower.contains("please")) {
            Extracted inst = extractInstructionKeyValue(q);
            if (inst != null) {
                store(userId, conversationId, sourceMessageId,
                        TYPE_INSTRUCTION, inst.key, inst.value, 0.8);
            }
        }
    }

    /**
     * @deprecated 由 {@link #extractUserMemory(long, long, long, String)} 取代；保留以兼容老调用方。
     */
    @Deprecated
    private String extractPreference(String text) {
        if (text == null) {
            return null;
        }
        String q = text.trim();
        String lower = q.toLowerCase();
        if (q.contains("记住") || lower.contains("remember")) {
            return compact(q);
        }
        if (q.contains("我喜欢") || q.contains("我希望") || q.contains("以后") || q.contains("偏好")) {
            return compact(q);
        }
        if (q.contains("用中文") || q.contains("简洁") || lower.contains("concise")) {
            return compact(q);
        }
        return null;
    }

    private Extracted extractPreferenceKeyValue(String q) {
        // 例："我喜欢简洁回答" -> key=answer_style, value=简洁回答
        // 例："我用中文交流"     -> key=language, value=中文
        String lower = q.toLowerCase();
        if (q.contains("用中文") || lower.contains("in chinese")) {
            return new Extracted("language", "中文");
        }
        if (q.contains("简洁") || lower.contains("concise")) {
            return new Extracted("answer_style", "简洁");
        }
        if (q.contains("我喜欢")) {
            return new Extracted("preference", compactAfter(q, "我喜欢"));
        }
        if (q.contains("我希望")) {
            return new Extracted("preference", compactAfter(q, "我希望"));
        }
        if (q.contains("偏好")) {
            return new Extracted("preference", compactAfter(q, "偏好"));
        }
        return null;
    }

    private Extracted extractProfileFact(String q) {
        // 必须有 "我叫/我是/我在/我的 + 名词" 结构
        String[][] patterns = {
                {"我叫", "name"},
                {"我是", "role"},
                {"我在", "school"},
                {"我的", "nickname"}
        };
        for (String[] p : patterns) {
            int idx = q.indexOf(p[0]);
            if (idx < 0) {
                continue;
            }
            String after = compactAfter(q, p[0]);
            if (after == null || after.isBlank()) {
                continue;
            }
            return new Extracted(p[1], after);
        }
        // 兜底：整句入 profile_fact，key=note
        return new Extracted("note", compact(q));
    }

    private Extracted extractInstructionKeyValue(String q) {
        // 例："以后请用 markdown" -> key=format, value=markdown
        String[] formatHints = {"markdown", "表格", "table", "bullet", "要点", "代码"};
        String lower = q.toLowerCase();
        for (String hint : formatHints) {
            if (q.contains(hint) || lower.contains(hint)) {
                return new Extracted("format", hint);
            }
        }
        // 兜底：把"以后/之后/请"后面的短语作为 value
        for (String trigger : new String[]{"以后", "之后", "请", "please"}) {
            int idx = lower.contains(trigger) ? q.indexOf(trigger) : -1;
            if (idx >= 0) {
                String after = compactAfter(q, trigger);
                if (after != null && !after.isBlank()) {
                    return new Extracted("instruction", after);
                }
            }
        }
        return null;
    }

    private void store(long userId, long conversationId, long sourceMessageId,
                       String memoryType, String key, String value, double confidence) {
        RagUserMemory entity = new RagUserMemory();
        entity.setId(idGenerator.nextId());
        entity.setUserId(userId);
        entity.setMemoryType(memoryType);
        entity.setKey(key);
        entity.setValue(value);
        entity.setContent(buildContent(key, value));
        entity.setConfidence(confidence);
        entity.setSourceConversationId(conversationId);
        entity.setSourceMessageId(sourceMessageId);
        mapper.insertUserMemory(entity);
    }

    private static String buildContent(String key, String value) {
        if (key == null || key.isBlank()) {
            return compact(value == null ? "" : value);
        }
        return compact(key + ":" + value);
    }

    private static String compactAfter(String source, String marker) {
        int idx = source.indexOf(marker);
        if (idx < 0) {
            return "";
        }
        String after = source.substring(idx + marker.length()).trim();
        return compact(after);
    }

    private static String compact(String value) {
        if (value == null) {
            return "";
        }
        String normalized = value.replaceAll("\\s+", " ").trim();
        if (normalized.length() <= 300) {
            return normalized;
        }
        return normalized.substring(0, 300);
    }

    private record Extracted(String key, String value) {
    }
}