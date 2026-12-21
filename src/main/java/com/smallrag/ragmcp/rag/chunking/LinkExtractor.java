package com.smallrag.ragmcp.rag.chunking;

import java.nio.charset.StandardCharsets;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 从 Markdown 文本中提取链接目标（保留原文，仅作为 metadata 输出）。
 *
 * <p>inline 链接只保留指向 .md/.markdown 的目标（排除绝对 URL、mail/ftp 等）；
 * wikilink 保留任意目标（Obsidian 笔记名）。inline 目标先剥离锚点与查询参数，再做
 * 百分号解码、去前导 {@code ./}；wikilink 是字面量笔记名，只做 strip 与 {@code ./} 去除
 * （F-7-9：不解码、不剥查询）。inline 优先扫描、跨类型统一保序去重并截断到 {@value #MAX_LINKS} 个。
 * 提取结果用于图查询（`links_to` 边），不参与任何切分决策。
 *
 * <p>已知限制（F-7-8 评估后不改）：引用式链接（{@code [文本][ref]}、{@code [ref]: a.md}
 * 定义）不提取。提取是按片段独立进行的，而定义常在文档末尾、与引用不在同一片段；
 * 正确支持需把文档级定义表贯穿切分管线，脚注误判与快捷引用的歧义也需额外规则，
 * 成本与本轮收益不成比例。需要引用式链接时改写为 inline 形式即可被提取。
 *
 * @author zjk
 */
public final class LinkExtractor {

    /** 单片段最多保留的链接数。 */
    private static final int MAX_LINKS = 32;

    /**
     * inline link：`[text](target "title")` 或 `[text](target)`。
     *
     * <p>文本允许一层嵌套方括号（如 {@code [![img](x.png)](a.md)}）；目标支持
     * CommonMark 的 {@code <my doc.md>} 尖括号形式与成对括号（如 {@code foo(1).md}）。
     */
    private static final Pattern INLINE_LINK = Pattern.compile(
            "\\[(?:[^\\[\\]]|\\[[^\\[\\]]*\\])*\\]\\(\\s*"
                    + "(?:<([^<>\\n]{1,512})>|((?:[^()\\s]|\\([^()\\n]{0,512}\\)){1,512}))"
                    + "(?:\\s+(?:\"[^\"]{0,512}\"|'[^']{0,512}'|\\([^()\\n]{0,512}\\))\\s*)?\\)");

    /** 行内代码：等长反引号串包围的内容。 */
    private static final Pattern INLINE_CODE = Pattern.compile("(`+)([^\\n]*?)\\1");

    /** 任意 URI scheme（{@code http:}、{@code file:}、{@code obsidian:} 等）。 */
    private static final Pattern SCHEME = Pattern.compile("^[a-zA-Z][a-zA-Z0-9+.-]*:");

    /** wikilink：`[[target]]`、`[[target#anchor]]`、`[[target|alias]]`；目标不含换行。 */
    private static final Pattern WIKILINK = Pattern.compile(
            "\\[\\[([^\\]|#\\n\\r]{1,512})(?:[#|][^\\]]*)?]]");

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
        String prose = withoutCode(text);
        Set<String> seen = new LinkedHashSet<>();
        for (Matcher matcher = INLINE_LINK.matcher(prose); matcher.find();) {
            String target = matcher.group(1) != null ? matcher.group(1) : matcher.group(2);
            normalize(target, true).ifPresent(seen::add);
            if (seen.size() >= MAX_LINKS) {
                return List.copyOf(seen);
            }
        }
        for (String target : wikilinks(prose)) {
            normalizeWikiTarget(target).ifPresent(seen::add);
            if (seen.size() >= MAX_LINKS) {
                return List.copyOf(seen);
            }
        }
        return List.copyOf(seen);
    }

    /**
     * 提取 wikilink 目标原文（{@code [[target]]}、{@code [[target#anchor]]}、{@code [[target|alias]]}
     * 都取 target），按首次出现去重，不做归一化；围栏代码与行内代码内的 wikilink 不算。
     * 切分器的 {@code wikilinks} 元数据与 {@link #extract} 的 wikilink 部分共用此方法，
     * 保证两处只维护一份正则。
     *
     * @param text 片段正文，可为 null
     * @return 去重后的目标列表（保留顺序）；无 wikilink 时返回空列表
     */
    static List<String> extractWikilinks(String text) {
        if (text == null || text.isBlank()) {
            return List.of();
        }
        return wikilinks(withoutCode(text));
    }

    private static List<String> wikilinks(String text) {
        Set<String> targets = new LinkedHashSet<>();
        for (Matcher matcher = WIKILINK.matcher(text); matcher.find();) {
            String target = matcher.group(1).strip();
            if (!target.isEmpty()) {
                targets.add(target);
            }
        }
        return List.copyOf(targets);
    }

    /**
     * 去掉围栏代码块、缩进代码块与行内代码：代码示例里的链接不是文档的真实链接。
     *
     * <p>围栏代码块（含围栏行与块内行）整体移除，行结构因此会改变；行内代码替换为空格，
     * 其余行原样保留（追加换行）。不能按行号对齐原文。
     *
     * @param text 片段正文
     * @return 去掉代码后的正文
     */
    private static String withoutCode(String text) {
        StringBuilder prose = new StringBuilder(text.length());
        boolean inFence = false;
        char fenceChar = 0;
        int fenceLength = 0;
        for (String rawLine : text.split("\n", -1)) {
            // F-7-7：CRLF 文本切行后尾带 \r——围栏正则 (.*)$ 不匹配 \r 会整体失配，
            // 须先去掉行尾 \r 再判定（与 MarkdownDocumentParser 的 \r\n 归一化同口径）
            String line = rawLine.endsWith("\r")
                    ? rawLine.substring(0, rawLine.length() - 1) : rawLine;
            if (inFence) {
                if (MarkdownDocumentParser.isFenceClose(line, fenceChar, fenceLength)) {
                    inFence = false;
                }
                continue;
            }
            Matcher fence = MarkdownDocumentParser.FENCE_START.matcher(line);
            if (fence.matches()) {
                String marker = fence.group(1);
                fenceChar = marker.charAt(0);
                fenceLength = marker.length();
                inFence = true;
                continue;
            }
            if (MarkdownDocumentParser.isIndentedCodeLine(line)) {
                continue;
            }
            prose.append(INLINE_CODE.matcher(line).replaceAll(" ")).append('\n');
        }
        return prose.toString();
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

    /**
     * wikilink 目标归一化（F-7-9）：Obsidian 笔记名是字面量，只做 strip 与去前导 {@code ./}。
     * {@code #anchor} 与 {@code |alias} 已由 {@link #WIKILINK} 正则在捕获组外截断；
     * 不做查询剥离（{@code [[Q&A?]]}）与百分号解码（{@code [[a%20b]]} 保持原样）。
     */
    private static Optional<String> normalizeWikiTarget(String target) {
        if (target == null) {
            return Optional.empty();
        }
        String trimmed = target.strip();
        if (trimmed.startsWith("./")) {
            trimmed = trimmed.substring(2).strip();
        }
        return trimmed.isEmpty() ? Optional.empty() : Optional.of(trimmed);
    }

    /** inline 链接目标归一化：剥锚点/查询 → 百分号解码 → scheme/协议相对过滤 → .md 扩展名。 */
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
        // 协议相对地址（//host/path）与任意 scheme（http:、file:、obsidian: 等）都不是本库目标
        if (trimmed.startsWith("//") || SCHEME.matcher(trimmed).find()) {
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
