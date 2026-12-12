package com.smallrag.ragmcp.rag.chunking;

import java.nio.charset.StandardCharsets;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.Locale;

/**
 * 从 Markdown 文本中提取链接目标（保留原文，仅作为 metadata 输出）。
 *
 * <p>inline 链接只保留指向 .md/.markdown 的目标（排除绝对 URL、mail/ftp 等）；
 * wikilink 保留任意目标（Obsidian 笔记名）。先剥离锚点与查询参数，再做
 * 百分号解码、去前导 {@code ./}，inline 优先扫描、跨类型统一保序去重并截断到 {@value #MAX_LINKS} 个。
 * 提取结果用于图查询（`links_to` 边），不参与任何切分决策。
 *
 * @author zjk
 */
public final class LinkExtractor {

    /** 单片段最多保留的链接数。 */
    private static final int MAX_LINKS = 32;

    /** inline link：`[text](target "title")` 或 `[text](target)`。 */
    private static final Pattern INLINE_LINK = Pattern.compile(
            "\\[(?:[^\\]\\[]+)\\]\\(([^)\\s]{1,512})(?:\\s+\"[^\"]{0,512}\"\\s*)?\\)");

    /** wikilink：`[[target]]`、`[[target#anchor]]`、`[[target|alias]]`。 */
    private static final Pattern WIKILINK = Pattern.compile(
            "\\[\\[([^\\]|#]{1,512})(?:[#|][^\\]]*)?]]");

    private LinkExtractor() {
    }

    /**
     * @param text 片段正文
     * @return 归一化后的链接目标列表（保留顺序，按首次出现去重）；无链接时返回空列表
     */
    public static List<String> extract(String text) {
        if (text == null || text.isBlank()) {
            return List.of();
        }
        Set<String> seen = new LinkedHashSet<>();
        for (Matcher matcher = INLINE_LINK.matcher(text); matcher.find();) {
            normalize(matcher.group(1), true).ifPresent(seen::add);
            if (seen.size() >= MAX_LINKS) {
                return List.copyOf(seen);
            }
        }
        for (String target : extractWikilinks(text)) {
            normalize(target, false).ifPresent(seen::add);
            if (seen.size() >= MAX_LINKS) {
                return List.copyOf(seen);
            }
        }
        return List.copyOf(seen);
    }

    /**
     * 提取 wikilink 目标原文（{@code [[target]]}、{@code [[target#anchor]]}、{@code [[target|alias]]}
     * 都取 target），按首次出现去重，不做归一化。切分器的 {@code wikilinks} 元数据与
     * {@link #extract} 的 wikilink 部分共用此方法，保证两处只维护一份正则。
     *
     * @param text 片段正文，可为 null
     * @return 去重后的目标列表（保留顺序）；无 wikilink 时返回空列表
     */
    static List<String> extractWikilinks(String text) {
        if (text == null || text.isBlank()) {
            return List.of();
        }
        Set<String> targets = new LinkedHashSet<>();
        for (Matcher matcher = WIKILINK.matcher(text); matcher.find();) {
            String target = matcher.group(1).strip();
            if (!target.isEmpty()) {
                targets.add(target);
            }
        }
        return List.copyOf(targets);
    }

    /** 纯百分号解码：仅处理 %XX（UTF-8 字节序），保留 '+'，不做表单解码。 */
    private static String percentDecode(String value) {
        if (value == null || !value.contains("%")) {
            return value;
        }
        StringBuilder result = new StringBuilder(value.length());
        java.io.ByteArrayOutputStream bytes = new java.io.ByteArrayOutputStream();
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c == '%' && i + 2 < value.length()) {
                int hi = Character.digit(value.charAt(i + 1), 16);
                int lo = Character.digit(value.charAt(i + 2), 16);
                if (hi >= 0 && lo >= 0) {
                    bytes.write((hi << 4) + lo);
                    i += 2;
                    continue;
                }
            }
            if (bytes.size() > 0) {
                result.append(bytes.toString(StandardCharsets.UTF_8));
                bytes.reset();
            }
            result.append(c);
        }
        if (bytes.size() > 0) {
            result.append(bytes.toString(StandardCharsets.UTF_8));
        }
        return result.toString();
    }

    private static Optional<String> normalize(String target, boolean requireMarkdown) {
        if (target == null) {
            return Optional.empty();
        }
        String trimmed = target.strip();
        int fragment = trimmed.indexOf('#');
        if (fragment >= 0) {
            trimmed = trimmed.substring(0, fragment);
        }
        int query = trimmed.indexOf('?');
        if (query >= 0) {
            trimmed = trimmed.substring(0, query);
        }
        // 先剥离原始串上的锚点/查询再解码，避免文件名中编码的 %23/%3F 被误截断
        trimmed = percentDecode(trimmed.strip()).strip();
        if (trimmed.isEmpty()) {
            return Optional.empty();
        }
        String lower = trimmed.toLowerCase(Locale.ROOT);
        if (lower.startsWith("http://") || lower.startsWith("https://") || lower.startsWith("ftp://")
                || lower.startsWith("mailto:") || lower.startsWith("tel:")) {
            return Optional.empty();
        }
        if (requireMarkdown && !(lower.endsWith(".md") || lower.endsWith(".markdown"))) {
            return Optional.empty();
        }
        if (trimmed.startsWith("./")) {
            trimmed = trimmed.substring(2);
        }
        return Optional.of(trimmed);
    }
}
