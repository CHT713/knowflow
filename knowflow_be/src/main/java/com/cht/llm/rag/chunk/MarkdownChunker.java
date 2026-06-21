package com.cht.llm.rag.chunk;

import com.cht.llm.rag.config.RagProperties;
import com.cht.llm.rag.model.RagChunk;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Markdown 切块器。
 *
 * ============================================================
 * 当前真实情况（面试不要吹）：
 *   切块策略 = heading-window（默认）。
 *   1) 先按 Markdown 标题（# / ## / ### ...）切成"段落"，得到每个段落的 headingPath；
 *   2) 对超长段落做字符滑窗切分，长度和重叠由 RagProperties 注入；
 *   3) 给每个 chunk 补上 prevChunkId / nextChunkId；
 *   4) 长度小于 minChars 的 chunk 直接丢弃。
 *
 *   缺点：仍然以"字符"为单位切；表格 / 代码块 / 图片没有被单独打 sourceType；
 *         召回时容易切到表格或代码块的中间，破坏语义。
 * ============================================================
 *
 * 升级规划（rag.chunk.strategy = structural | structural-parent-child）：
 *   1) 结构优先：用 Markdown AST 把 H1/H2/H3、段落、列表、代码块、表格、图片说明各自成块；
 *   2) 表格 / 代码块 / 图片说明 走单独 sourceType：table / code / image-caption，
 *      headingPath 末尾加 [table] / [code] / [image-caption] 标记，
 *      RagIndexService 据此写到 ES metadata.sourceType；
 *   3) 超长段落改用 sentence-window 滑窗（按中文句号 / 英文 . 切），不再按字符硬切；
 *   4) structural-parent-child 模式：再额外生成"父 chunk"（小节级，含子 chunk 全部文本），
 *      用于召回时拿小 chunk、给模型补上下文时拿 parent chunk。
 *
 * 切块策略切换完全由 RagProperties.chunk.strategy 决定，老调用方走默认 heading-window 行为不变。
 */
@Component
public class MarkdownChunker {

    private final RagProperties props;

    // Markdown 表格 / 代码块 / 图片 的简单识别
    private static final Pattern CODE_FENCE = Pattern.compile("```[a-zA-Z0-9_+\\-]*\\n[\\s\\S]*?```");
    private static final Pattern TABLE_ROW = Pattern.compile("^\\s*\\|.*\\|\\s*$");
    private static final Pattern TABLE_SEP = Pattern.compile("^\\s*\\|?\\s*:?-+:?\\s*(\\|\\s*:?-+:?\\s*)+\\|?\\s*$");
    private static final Pattern IMAGE_LINE = Pattern.compile("!\\[[^\\]]*\\]\\([^)]+\\)");
    private static final Pattern ZH_SENTENCE = Pattern.compile("[。！？!?]\\s*");

    public MarkdownChunker(RagProperties props) {
        this.props = props;
    }

    public List<RagChunk> chunk(long postId, String markdown) {
        if (markdown == null || markdown.isEmpty()) {
            return List.of();
        }
        String strategy = props.getChunk().getStrategy() == null ? "heading-window" : props.getChunk().getStrategy().toLowerCase();
        return switch (strategy) {
            case "structural" -> structuralChunk(postId, markdown, false);
            case "structural-parent-child" -> structuralChunk(postId, markdown, true);
            default -> headingWindowChunk(postId, markdown);
        };
    }

    // ============================================================
    // 当前真实实现：heading-window（保留原行为）
    // ============================================================
    private List<RagChunk> headingWindowChunk(long postId, String markdown) {
        int max = props.getChunk().getMaxChars();
        int overlap = props.getChunk().getOverlapChars();
        int minChars = props.getChunk().getMinChars();

        List<Segment> segments = splitByHeading(markdown);
        List<RagChunk> rawChunks = new ArrayList<>();
        for (Segment seg : segments) {
            // agents.md §17：深层 heading 归一化到最近 3 级主路径
            // 当前 splitByHeading 只识别 # / ## / ###，####+ 被当成正文（headingPath 只保留前 3 级）。
            // 这里再过一遍保险：把已经拼好的 headingPath 截到最近 3 级，避免外部调用方手动注入
            // 多层级 headingPath 时 metadata 爆炸。
            String normalizedHeading = normalizeHeadingDepth(seg.headingPath, MAX_HEADING_DEPTH);
            List<String> slices = slidingWindow(seg.body, max, overlap);
            for (String slice : slices) {
                if (shouldDropShortSlice(seg, slice, minChars, slices.size())) continue;
                rawChunks.add(new RagChunk(
                        null, postId, rawChunks.size(), normalizedHeading, slice, null, null
                ));
            }
        }
        return linkAdjacent(postId, rawChunks);
    }

    /** agents.md §17：heading 深度上限。超过此深度的层级会被截断到最近 MAX_HEADING_DEPTH 级。 */
    static final int MAX_HEADING_DEPTH = 3;

    /**
     * 把 "A/B/C/D/E" 这类 headingPath 截断到最近 MAX_HEADING_DEPTH 级。
     * 输入允许 null / 空 / 不足 MAX_HEADING_DEPTH 级：原样返回。
     * 仅按 "/" 切分；不解析 Markdown 原文。
     */
    static String normalizeHeadingDepth(String headingPath, int maxDepth) {
        if (headingPath == null || headingPath.isBlank() || maxDepth <= 0) return headingPath;
        String[] parts = headingPath.split("/");
        if (parts.length <= maxDepth) return headingPath;
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < maxDepth; i++) {
            if (i > 0) sb.append('/');
            sb.append(parts[i]);
        }
        return sb.toString();
    }

    // minChars filters empty/noisy fragments. A short heading section is kept
    // because it can be a complete fact such as a definition or list item.
    private static boolean shouldDropShortSlice(Segment seg, String slice, int minChars, int sliceCount) {
        if (slice == null || slice.isBlank()) {
            return true;
        }
        if (slice.length() >= minChars) {
            return false;
        }
        return !(sliceCount == 1
                && seg != null
                && seg.headingPath != null
                && !seg.headingPath.isBlank()
                && hasNonHeadingContent(slice));
    }

    private static boolean hasNonHeadingContent(String text) {
        String[] lines = text.split("\\R");
        for (String line : lines) {
            if (line == null) {
                continue;
            }
            String trimmed = line.trim();
            if (trimmed.isEmpty()) {
                continue;
            }
            if (headingLevel(trimmed) > 0) {
                continue;
            }
            return true;
        }
        return false;
    }

    /** 段落载体：标题路径 + 正文 */
    private record Segment(String headingPath, String body) {}

    private List<Segment> splitByHeading(String markdown) {
        List<Segment> out = new ArrayList<>();
        String[] lines = markdown.split("\r?\n");
        String[] headingStack = new String[]{"", "", ""};
        StringBuilder buf = new StringBuilder();

        for (String line : lines) {
            int level = headingLevel(line);
            if (level > 0) {
                if (buf.length() > 0) {
                    out.add(new Segment(joinHeadingPath(headingStack), buf.toString()));
                    buf.setLength(0);
                }
                String title = extractHeadingText(line, level);
                headingStack[level - 1] = title;
                for (int i = level; i < headingStack.length; i++) headingStack[i] = "";
            }
            buf.append(line).append('\n');
        }
        if (buf.length() > 0) {
            out.add(new Segment(joinHeadingPath(headingStack), buf.toString()));
        }
        return out;
    }

    private static int headingLevel(String line) {
        if (line == null || line.isEmpty() || line.charAt(0) != '#') return 0;
        int n = 0;
        while (n < line.length() && line.charAt(n) == '#' && n < 3) n++;
        if (n == 0 || n > 3) return 0;
        if (n >= line.length()) return 0;
        char c = line.charAt(n);
        return (c == ' ' || c == '\t') ? n : 0;
    }

    private static String extractHeadingText(String line, int level) {
        int start = level;
        while (start < line.length() && (line.charAt(start) == ' ' || line.charAt(start) == '\t')) start++;
        return line.substring(start).trim();
    }

    private static String joinHeadingPath(String[] stack) {
        StringBuilder sb = new StringBuilder();
        for (String s : stack) {
            if (s == null || s.isEmpty()) continue;
            if (sb.length() > 0) sb.append('/');
            sb.append(s);
        }
        return sb.toString();
    }

    /** 字符滑窗切分（heading-window 用） */
    private static List<String> slidingWindow(String text, int max, int overlap) {
        if (text.length() <= max) return List.of(text);
        List<String> out = new ArrayList<>();
        int start = 0;
        int step = Math.max(1, max - overlap);
        while (start < text.length()) {
            int end = Math.min(start + max, text.length());
            out.add(text.substring(start, end));
            if (end >= text.length()) break;
            start += step;
        }
        return out;
    }

    // ============================================================
    // 升级规划：structural / structural-parent-child
    // 注意：当前项目里 strategy 默认 heading-window；以下代码走"备好但未启用"路线。
    // ============================================================

    /** 结构化切块 + 可选 parent-child。 */
    private List<RagChunk> structuralChunk(long postId, String markdown, boolean withParent) {
        List<RagChunk> rawChunks = new ArrayList<>();
        List<Segment> segments = splitByHeading(markdown);
        int minChars = props.getChunk().getMinChars();
        int childMax = props.getChunk().getMaxChars();

        for (Segment seg : segments) {
            // 在 segment 内做"块级 AST 解析"：识别代码块 / 表格 / 图片说明 / 普通段落
            List<RawBlock> blocks = splitBlocks(seg.body);
            for (RawBlock b : blocks) {
                if (b.text == null || b.text.isBlank()) continue;
                String headingWithTag = tagHeading(seg.headingPath, b.type);
                if (b.type == BlockType.CODE || b.type == BlockType.TABLE || b.type == BlockType.IMAGE) {
                    // 整块成 chunk，不再二次切
                    if (b.text.length() < minChars) continue;
                    rawChunks.add(new RagChunk(
                            null, postId, rawChunks.size(), headingWithTag, b.text, null, null
                    ));
                } else {
                    // 普通段落：按句子滑窗切
                    for (String s : sentenceWindow(b.text, childMax)) {
                        if (s.length() < minChars) continue;
                        rawChunks.add(new RagChunk(
                                null, postId, rawChunks.size(), headingWithTag, s, null, null
                        ));
                    }
                }
            }

            // parent-child 模式：给整段再加一个 parent chunk，含全部子 chunk 文本
            if (withParent) {
                String parentText = seg.body.length() > props.getChunk().getParentMaxChars()
                        ? seg.body.substring(0, props.getChunk().getParentMaxChars())
                        : seg.body;
                rawChunks.add(new RagChunk(
                        null, postId, rawChunks.size(),
                        "PARENT/" + (seg.headingPath == null ? "" : seg.headingPath),
                        parentText, null, null
                ));
            }
        }
        return linkAdjacent(postId, rawChunks);
    }

    /** heading 末尾追加 [table] / [code] / [image-caption] 标记，方便 RagIndexService 判 sourceType */
    private static String tagHeading(String heading, BlockType type) {
        String base = heading == null ? "" : heading;
        return switch (type) {
            case TABLE -> base.isEmpty() ? "[table]" : base + " [table]";
            case CODE -> base.isEmpty() ? "[code]" : base + " [code]";
            case IMAGE -> base.isEmpty() ? "[image-caption]" : base + " [image-caption]";
            default -> base;
        };
    }

    private enum BlockType { TEXT, CODE, TABLE, IMAGE }

    private record RawBlock(BlockType type, String text) {}

    /**
     * 块级 AST 解析（极简版）：
     *   - 优先抽出 ```fenced code``` 整段；
     *   - 再在剩余文本里抽连续 |xxx| 行 + 一行 |---|---| 这种表分隔，组成 table；
     *   - 抽 ![alt](url) 单独成块（图说明正文就是 alt 文本 + URL）；
     *   - 其余按段落切。
     */
    private List<RawBlock> splitBlocks(String body) {
        List<RawBlock> out = new ArrayList<>();
        int cursor = 0;
        String remaining = body;

        // 1) fenced code
        Matcher cm = CODE_FENCE.matcher(remaining);
        while (cm.find()) {
            if (cm.start() > cursor) {
                out.addAll(splitTextOrTableOrImage(remaining.substring(cursor, cm.start())));
            }
            out.add(new RawBlock(BlockType.CODE, cm.group()));
            cursor = cm.end();
        }
        if (cursor < remaining.length()) {
            out.addAll(splitTextOrTableOrImage(remaining.substring(cursor)));
        }
        return out;
    }

    private List<RawBlock> splitTextOrTableOrImage(String s) {
        List<RawBlock> out = new ArrayList<>();
        String[] lines = s.split("\n", -1);
        int i = 0;
        StringBuilder textBuf = new StringBuilder();
        while (i < lines.length) {
            String line = lines[i];
            if (TABLE_ROW.matcher(line).matches()
                    && i + 1 < lines.length
                    && TABLE_SEP.matcher(lines[i + 1]).matches()) {
                // 收集从 i 开始的连续表行（首行 + 分隔 + 数据行）
                if (textBuf.length() > 0) {
                    out.add(new RawBlock(BlockType.TEXT, textBuf.toString()));
                    textBuf.setLength(0);
                }
                StringBuilder table = new StringBuilder();
                table.append(line).append('\n').append(lines[i + 1]).append('\n');
                int j = i + 2;
                while (j < lines.length && TABLE_ROW.matcher(lines[j]).matches()) {
                    table.append(lines[j]).append('\n');
                    j++;
                }
                out.add(new RawBlock(BlockType.TABLE, table.toString()));
                i = j;
                continue;
            }
            // 图片
            if (IMAGE_LINE.matcher(line).find()) {
                if (textBuf.length() > 0) {
                    out.add(new RawBlock(BlockType.TEXT, textBuf.toString()));
                    textBuf.setLength(0);
                }
                out.add(new RawBlock(BlockType.IMAGE, line));
                i++;
                continue;
            }
            textBuf.append(line).append('\n');
            i++;
        }
        if (textBuf.length() > 0) {
            out.add(new RawBlock(BlockType.TEXT, textBuf.toString()));
        }
        return out;
    }

    /** 句子级滑窗：按中文 / 英文 句号 切，再合并到 max 附近；最后一片允许短 */
    private static List<String> sentenceWindow(String text, int max) {
        if (text.length() <= max) return List.of(text);
        List<String> out = new ArrayList<>();
        // 先按句号切成"句"
        List<String> sents = new ArrayList<>();
        Matcher m = ZH_SENTENCE.matcher(text);
        int last = 0;
        while (m.find()) {
            sents.add(text.substring(last, m.end()));
            last = m.end();
        }
        if (last < text.length()) sents.add(text.substring(last));
        if (sents.isEmpty()) sents.add(text);

        StringBuilder buf = new StringBuilder();
        for (String s : sents) {
            if (buf.length() + s.length() > max && buf.length() > 0) {
                out.add(buf.toString());
                buf.setLength(0);
            }
            buf.append(s);
        }
        if (buf.length() > 0) out.add(buf.toString());
        return out;
    }

    // 公共：把 null chunkId / null prev/next 补齐
    private List<RagChunk> linkAdjacent(long postId, List<RagChunk> rawChunks) {
        List<RagChunk> result = new ArrayList<>(rawChunks.size());
        for (int i = 0; i < rawChunks.size(); i++) {
            RagChunk cur = rawChunks.get(i);
            String id = RagChunk.formatChunkId(postId, i);
            String prev = i > 0 ? RagChunk.formatChunkId(postId, i - 1) : null;
            String next = i < rawChunks.size() - 1 ? RagChunk.formatChunkId(postId, i + 1) : null;
            result.add(new RagChunk(id, cur.postId(), cur.position(), cur.headingPath(), cur.text(), prev, next));
        }
        return result;
    }
}
