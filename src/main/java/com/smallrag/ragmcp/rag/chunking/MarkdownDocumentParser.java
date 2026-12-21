package com.smallrag.ragmcp.rag.chunking;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * Markdown 结构解析：YAML frontmatter、块级解析与按标题分节。
 *
 * <p>从 {@link MarkdownChunker} 拆出的纯结构层，不切分、不调用 Embedding：
 * 只把原文解析为 {@link Block} 列表，并组装带标题路径元数据的 {@link Section}。
 *
 * @author zjk
 */
final class MarkdownDocumentParser {

    /** 标题元数据字段；结构层是唯一所有者，编排层反向引用。 */
    static final String FIELD_HEADING = "heading";
    static final String FIELD_HEADING_LEVEL = "heading_level";
    static final String FIELD_HEADING_PATH = "heading_path";

    private static final Pattern HEADING = Pattern.compile("^ {0,3}(#{1,6})\\s+(.*?)(?:\\s+#+)?\\s*$");
    // F-7-3：下划线行前导空白上限 3 个空格（CommonMark），4+ 空格只是段落续行
    private static final Pattern SETEXT_UNDERLINE = Pattern.compile("^ {0,3}(=+|-+)\\s*$");
    static final Pattern FENCE_START = Pattern.compile("^ {0,3}(`{3,}|~{3,})(.*)$");
    private static final Pattern LIST_ITEM = Pattern.compile("^(\\s*)([-*+]|\\d+[.)])\\s+(.*)$");
    private static final Pattern HORIZONTAL_RULE = Pattern.compile(
            "^ {0,3}(?:(?:\\*\\s*){3,}|(?:-\\s*){3,}|(?:_\\s*){3,})$");
    // F-7-6：重复组改 * 以识别 GFM 单列表格（| --- |）；isTableStart 另要求分隔行含 |，
    // 防止纯 --- 被当成一列分隔行而吞掉 Setext/HR 语义
    private static final Pattern TABLE_SEPARATOR = Pattern.compile(
            "^\\s*\\|?\\s*:?-{3,}:?\\s*(?:\\|\\s*:?-{3,}:?\\s*)*\\|?\\s*$");
    private static final Pattern CALLOUT = Pattern.compile("^\\s*>\\s*\\[!.*");

    /**
     * 能证明 {@code --- ... ---} 是 frontmatter 的已知键：与 {@link #putFrontMatter}
     * 提取的字段一致。未知键不构成证据（见 {@link #parseFrontMatter}）。
     */
    private static final Set<String> KNOWN_FRONT_MATTER_KEYS =
            Set.of("title", "tags", "aliases", "description");

    private MarkdownDocumentParser() {
    }

    /**
     * 块级解析（F-7-11）：返回块列表与分节。{@code blocks} 字段仅供同包测试断言块类型/正文，
     * 生产路径应走 {@link #parseSections}——生产代码只读 sections，不携带也读不到块列表。
     *
     * @param markdown          Markdown 原文
     * @param headingSeparator  标题路径分隔符，例如 " &gt; "
     * @param inheritedMetadata 从父块继承的元数据，可为空
     * @return 解析结果：块列表（仅测试使用）与按标题划分的 section（含合并后的元数据）
     */
    static ParsedDocument parse(String markdown,
            String headingSeparator,
            Map<String, Object> inheritedMetadata) {
        PreparedInput prepared = prepare(markdown);
        List<Block> blocks = parseBlocks(prepared.body());
        List<Section> sections = buildSections(blocks, headingSeparator, inheritedMetadata,
                prepared.metadata());
        return new ParsedDocument(blocks, sections);
    }

    /**
     * 生产路径入口：只返回按标题划分的 section，不构造 {@link ParsedDocument}。
     *
     * @param markdown          Markdown 原文
     * @param headingSeparator  标题路径分隔符，例如 " &gt; "
     * @param inheritedMetadata 从父块继承的元数据，可为空
     * @return 按标题划分的 section（含合并后的元数据）
     */
    static List<Section> parseSections(String markdown,
            String headingSeparator,
            Map<String, Object> inheritedMetadata) {
        PreparedInput prepared = prepare(markdown);
        List<Block> blocks = parseBlocks(prepared.body());
        return buildSections(blocks, headingSeparator, inheritedMetadata, prepared.metadata());
    }

    /** 归一化（CRLF、前导空行）+ frontmatter 剥离的公共前置步骤。 */
    private static PreparedInput prepare(String markdown) {
        String normalized = markdown.replace("\r\n", "\n").replace('\r', '\n');
        // 只去掉前导空行与尾部空白：strip() 会吃掉首行缩进，开头的缩进代码块因此被误判为段落
        normalized = normalized.replaceFirst("^(?:[ \t]*\n)+", "").stripTrailing();
        Parsed parsed = parseFrontMatter(normalized);
        return new PreparedInput(parsed.body(), parsed.metadata());
    }

    private record PreparedInput(String body, Map<String, Object> metadata) {
    }

    /**
     * 解析 YAML frontmatter，返回正文和可用的元数据。
     *
     * <p>识别是启发式的：文档以列 0 的 {@code ---} 开头，在下一条列 0 的
     * {@code ---}/{@code ...} 之前存在列 0 的<b>已知键</b>（{@code title}、{@code tags}、
     * {@code aliases}、{@code description}）时，整段按 frontmatter 处理。键名口径与
     * {@link #parseFrontMatterMetadata} 一致：{@code strip()} 后不区分大小写；缩进行是
     * 上一键的续行，注释行（{@code #}）与列表项（{@code - }）不算键。
     *
     * <p>未知键不构成 frontmatter 证据：{@code ---\nNote: 正文\n---} 按普通 Markdown
     * 解析（水平线 + 段落/Setext 标题），正文不会被静默吞掉。代价是真正的
     * frontmatter 若只含未知键会被当作正文，因此常用字段必须列在已知键集合中。
     */
    private static Parsed parseFrontMatter(String markdown) {
        String[] lines = markdown.split("\n", -1);
        if (lines.length < 3 || !"---".equals(lines[0].stripTrailing())) {
            return new Parsed(markdown, Map.of());
        }

        int end = -1;
        for (int i = 1; i < lines.length; i++) {
            // 关闭分隔符必须在列 0：YAML block scalar 的内容行可以合法是缩进的 ---/...
            String line = lines[i].stripTrailing();
            if ("---".equals(line) || "...".equals(line)) {
                end = i;
                break;
            }
        }
        if (end < 0) {
            return new Parsed(markdown, Map.of());
        }

        // 只有中间确实存在已知 YAML 键时才按 frontmatter 处理：
        // 任意 key: 行会把 "---\nNote: 正文\n---" 这样的正文误判并整段丢弃
        boolean hasKnownKey = false;
        for (int i = 1; i < end; i++) {
            if (isKnownFrontMatterKeyLine(lines[i])) {
                hasKnownKey = true;
                break;
            }
        }
        if (!hasKnownKey) {
            return new Parsed(markdown, Map.of());
        }

        Map<String, Object> metadata = parseFrontMatterMetadata(
                Arrays.asList(lines).subList(1, end));
        // 与无 frontmatter 时一致：只去掉前导空行与尾部空白，strip() 会吃掉正文首行缩进
        String body = String.join("\n", Arrays.copyOfRange(lines, end + 1, lines.length))
                .replaceFirst("^(?:[ \t]*\n)+", "")
                .stripTrailing();
        return new Parsed(body, metadata);
    }

    /**
     * 列 0 的已知 frontmatter 键行判定，与 {@link #parseFrontMatterMetadata} 的键识别一致：
     * 缩进行是续行、注释与列表项不是键，键名 strip 后转小写再比对。
     */
    private static boolean isKnownFrontMatterKeyLine(String rawLine) {
        if (rawLine.isEmpty() || Character.isWhitespace(rawLine.charAt(0))) {
            return false;
        }
        String line = rawLine.strip();
        if (line.isEmpty() || line.startsWith("#") || line.startsWith("- ")) {
            return false;
        }
        int colon = line.indexOf(':');
        if (colon <= 0) {
            return false;
        }
        String key = line.substring(0, colon).strip().toLowerCase(Locale.ROOT);
        return KNOWN_FRONT_MATTER_KEYS.contains(key);
    }

    /**
     * 只提取对检索有用的常见 frontmatter 字段，避免把任意 YAML 塞进向量 payload。
     */
    private static Map<String, Object> parseFrontMatterMetadata(List<String> lines) {
        Map<String, Object> metadata = new LinkedHashMap<>();
        String currentKey = null;
        List<String> currentValues = new ArrayList<>();
        boolean blockScalar = false;
        char blockScalarStyle = 0;
        // F-7-19：块标量基准缩进（首个内容行的前导空白数），相对缩进据此保留
        int blockScalarIndent = -1;

        for (String rawLine : lines) {
            String line = rawLine.strip();
            if (line.isEmpty()) {
                continue;
            }
            if (!blockScalar && line.startsWith("#")) {
                continue;
            }
            // 只有列 0 的行才开始新 key；缩进行属于当前 key（块标量按文本行收集）
            boolean indented = !rawLine.isEmpty() && Character.isWhitespace(rawLine.charAt(0));
            if (indented) {
                if (currentKey == null) {
                    continue;
                }
                if (blockScalar) {
                    // 保留相对基准缩进：首行确定基准，后续行只裁掉基准宽度的前导空白
                    if (blockScalarIndent < 0) {
                        blockScalarIndent = leadingWhitespaceCount(rawLine);
                    }
                    currentValues.add(stripLeadingUpTo(rawLine, blockScalarIndent));
                } else if (line.startsWith("- ")) {
                    currentValues.add(unquote(line.substring(2).strip()));
                } else if (currentValues.isEmpty()) {
                    currentValues.add(line);
                } else {
                    int last = currentValues.size() - 1;
                    currentValues.set(last, currentValues.get(last) + " " + line);
                }
                continue;
            }
            if (line.startsWith("- ") && currentKey != null && !blockScalar) {
                currentValues.add(unquote(line.substring(2).strip()));
                continue;
            }

            int colon = line.indexOf(':');
            if (colon <= 0) {
                continue;
            }
            putFrontMatter(metadata, currentKey, currentValues,
                    blockScalarSeparator(blockScalar, blockScalarStyle));
            currentKey = line.substring(0, colon).strip().toLowerCase(Locale.ROOT);
            String value = line.substring(colon + 1).strip();
            currentValues = new ArrayList<>();
            blockScalar = value.matches("[|>][+-]?");
            blockScalarStyle = blockScalar ? value.charAt(0) : 0;
            blockScalarIndent = -1;
            if (!value.isEmpty() && !blockScalar) {
                currentValues.add(unquote(value));
            }
        }
        putFrontMatter(metadata, currentKey, currentValues,
                blockScalarSeparator(blockScalar, blockScalarStyle));
        return metadata;
    }

    /** 行首连续空白字符数（空格/制表符各计 1）。 */
    private static int leadingWhitespaceCount(String line) {
        int count = 0;
        while (count < line.length() && Character.isWhitespace(line.charAt(count))) {
            count++;
        }
        return count;
    }

    /** 去掉至多 {@code max} 个前导空白字符；行内相对缩进（超出基准的部分）原样保留。 */
    private static String stripLeadingUpTo(String line, int max) {
        int count = 0;
        while (count < line.length() && count < max && Character.isWhitespace(line.charAt(count))) {
            count++;
        }
        return line.substring(count);
    }

    /**
     * 块标量的行连接符：{@code |} 保留换行，{@code >} 折叠为空格；
     * 普通字段仍用逗号（与 flow 序列的历史格式一致）。
     */
    private static String blockScalarSeparator(boolean blockScalar, char style) {
        if (!blockScalar) {
            return ", ";
        }
        return style == '|' ? "\n" : " ";
    }

    private static void putFrontMatter(Map<String, Object> metadata, String key, List<String> values,
            String separator) {
        if (key == null || values.isEmpty()) {
            return;
        }
        String value = String.join(separator, values);
        if (value.startsWith("[") && value.endsWith("]")) {
            // flow 序列逐元素去引号，使 ["a", "b"] 与 [a, b] 得到同样的标签；
            // 只按顶层逗号切分：引号或嵌套括号内的逗号属于元素本身
            value = splitFlowSequence(value.substring(1, value.length() - 1)).stream()
                    .map(String::strip)
                    .filter(element -> !element.isEmpty())
                    .map(MarkdownDocumentParser::unquote)
                    .collect(Collectors.joining(", "));
        }
        switch (key) {
            case "title" -> metadata.put("frontmatter_title", value);
            case "tags" -> metadata.put("frontmatter_tags", value);
            case "aliases" -> metadata.put("frontmatter_aliases", value);
            case "description" -> metadata.put("frontmatter_description", value);
            default -> {
                // 其它 frontmatter 字段暂不进入 payload
            }
        }
    }

    /**
     * 按顶层逗号切分 YAML flow 序列内容：跟踪引号与方括号/花括号深度，
     * {@code ["a,b", c]} 得到 {@code ["a,b", c]} 两个元素而不是三个。
     */
    private static List<String> splitFlowSequence(String value) {
        List<String> elements = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        char quote = 0;
        int depth = 0;
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (quote != 0) {
                current.append(c);
                if (c == quote) {
                    quote = 0;
                }
                continue;
            }
            if (c == '"' || c == '\'') {
                quote = c;
            } else if (c == '[' || c == '{') {
                depth++;
            } else if ((c == ']' || c == '}') && depth > 0) {
                depth--;
            } else if (c == ',' && depth == 0) {
                elements.add(current.toString());
                current.setLength(0);
                continue;
            }
            current.append(c);
        }
        elements.add(current.toString());
        return elements;
    }

    private static String unquote(String value) {
        if (value.length() >= 2) {
            char first = value.charAt(0);
            char last = value.charAt(value.length() - 1);
            if ((first == '"' && last == '"') || (first == '\'' && last == '\'')) {
                return value.substring(1, value.length() - 1);
            }
        }
        return value;
    }

    private static List<Block> parseBlocks(String body) {
        List<Block> blocks = new ArrayList<>();
        String[] lines = body.split("\n", -1);
        int i = 0;

        while (i < lines.length) {
            String line = lines[i];
            if (line.isBlank()) {
                i++;
                continue;
            }

            Matcher fence = FENCE_START.matcher(line);
            if (fence.matches()) {
                String marker = fence.group(1);
                char fenceChar = marker.charAt(0);
                int fenceLength = marker.length();
                List<String> content = new ArrayList<>();
                // 开启围栏行不是代码内容：行尾空白属于围栏语法
                content.add(line.stripTrailing());
                i++;
                while (i < lines.length) {
                    String current = lines[i];
                    i++;
                    if (isFenceClose(current, fenceChar, fenceLength)) {
                        // 关闭围栏同样不是代码内容
                        content.add(current.stripTrailing());
                        break;
                    }
                    // 代码内容原样保留（含行尾空白）：代码的空白属于内容
                    content.add(current);
                }
                blocks.add(new Block(BlockType.CODE, String.join("\n", content), 0, null));
                continue;
            }

            String stripped = line.strip();
            if (stripped.startsWith("$$") && !isIndentedCodeLine(line)) {
                List<String> content = new ArrayList<>();
                content.add(line.stripTrailing());
                i++;
                if (!stripped.equals("$$") && stripped.endsWith("$$") && stripped.length() >= 4) {
                    // 单行 $$...$$（含空的 $$$$），不继续吞后续内容；未闭合的 "$$ x" 必须按多行块收集
                    blocks.add(new Block(BlockType.MATH, content.get(0).strip(), 0, null));
                    continue;
                }
                boolean closed = false;
                for (int j = i; j < lines.length; j++) {
                    if ("$$".equals(lines[j].strip())) {
                        closed = true;
                        break;
                    }
                }
                if (!closed) {
                    // 没有闭合的 $$：按普通段落处理，不能把后续整篇吞进数学块
                    blocks.add(new Block(BlockType.PARAGRAPH, line.strip(), 0, null));
                    continue;
                }
                while (i < lines.length) {
                    String current = lines[i];
                    content.add(current.stripTrailing());
                    i++;
                    if ("$$".equals(current.strip())) {
                        break;
                    }
                }
                blocks.add(new Block(BlockType.MATH, String.join("\n", content), 0, null));
                continue;
            }

            Matcher heading = HEADING.matcher(line);
            if (heading.matches() && !heading.group(2).isBlank()) {
                int level = heading.group(1).length();
                String text = heading.group(2).strip();
                blocks.add(new Block(BlockType.HEADING, line.strip(), level, text));
                i++;
                continue;
            }

            if (HORIZONTAL_RULE.matcher(line).matches()) {
                blocks.add(new Block(BlockType.HR, line.strip(), 0, null));
                i++;
                continue;
            }

            if (isTableStart(lines, i)) {
                List<String> content = new ArrayList<>();
                content.add(lines[i].stripTrailing());
                i++;
                // 表格在空行或另一个块级结构处结束；否则 # 标题 | x、> 引用 | x 会被吞进表格
                while (i < lines.length && !endsTable(lines, i) && lines[i].contains("|")) {
                    content.add(lines[i].stripTrailing());
                    i++;
                }
                blocks.add(new Block(BlockType.TABLE, String.join("\n", content).strip(), 0, null));
                continue;
            }

            if (line.stripLeading().startsWith(">") && !isIndentedCodeLine(line)) {
                List<String> content = new ArrayList<>();
                boolean callout = false;
                while (i < lines.length) {
                    String current = lines[i];
                    if (current.isBlank()) {
                        if (i + 1 < lines.length && lines[i + 1].stripLeading().startsWith(">")) {
                            content.add("");
                            i++;
                            continue;
                        }
                        break;
                    }
                    if (!current.stripLeading().startsWith(">")) {
                        // F-7-5：惰性续行——无标记普通行紧跟引用正文时仍属同一块
                        if (!content.isEmpty() && !content.getLast().isBlank()
                                && !isBlockStart(lines, i)) {
                            content.add(current.stripTrailing());
                            i++;
                            continue;
                        }
                        break;
                    }
                    if (CALLOUT.matcher(current).matches()) {
                        callout = true;
                    }
                    content.add(current.stripTrailing());
                    i++;
                }
                blocks.add(new Block(callout ? BlockType.CALLOUT : BlockType.QUOTE,
                        String.join("\n", content).strip(), 0, null));
                continue;
            }

            Matcher list = LIST_ITEM.matcher(line);
            if (list.matches() && !isIndentedCodeLine(line)) {
                int indent = leadingSpaces(line);
                List<String> content = new ArrayList<>();
                content.add(line.stripTrailing());
                i++;
                while (i < lines.length) {
                    String current = lines[i];
                    if (current.isBlank()) {
                        int next = i + 1;
                        while (next < lines.length && lines[next].isBlank()) {
                            next++;
                        }
                        if (next < lines.length
                                && (leadingSpaces(lines[next]) > indent
                                || LIST_ITEM.matcher(lines[next]).matches())) {
                            content.add("");
                            i++;
                            continue;
                        }
                        break;
                    }
                    Matcher nextItem = LIST_ITEM.matcher(current);
                    if (nextItem.matches() && leadingSpaces(current) <= indent) {
                        break;
                    }
                    if (leadingSpaces(current) > indent) {
                        content.add(current.stripTrailing());
                        i++;
                        continue;
                    }
                    // F-7-5：惰性续行——无标记普通行紧跟列表项正文时仍属同一项
                    if (!isBlockStart(lines, i)) {
                        content.add(current.stripTrailing());
                        i++;
                        continue;
                    }
                    break;
                }
                blocks.add(new Block(BlockType.LIST_ITEM, String.join("\n", content).strip(), 0, null));
                continue;
            }

            if (line.startsWith("    ") || line.startsWith("\t")) {
                List<String> content = new ArrayList<>();
                while (i < lines.length
                        && (isIndentedCodeLine(lines[i]) || lines[i].isBlank())) {
                    content.add(lines[i]);
                    i++;
                }
                // 保留缩进代码的原始行；只去掉块末尾用于分隔的空行
                blocks.add(new Block(BlockType.CODE, joinCodeLines(content), 0, null));
                continue;
            }

            List<String> content = new ArrayList<>();
            while (i < lines.length && !lines[i].isBlank() && !isBlockStart(lines, i)) {
                if (!content.isEmpty() && SETEXT_UNDERLINE.matcher(lines[i]).matches()) {
                    // 下划线留给下面的整体升级分支，不能先并进段落
                    break;
                }
                content.add(lines[i].stripTrailing());
                i++;
            }
            // F-7-4：Setext 下划线升级整个前置段落（a\nb\n--- 是内容为 "a\nb" 的两行标题），
            // 不再拆成“段落 a”+“标题 b”
            if (i < lines.length && !content.isEmpty()
                    && SETEXT_UNDERLINE.matcher(lines[i]).matches()) {
                String underline = lines[i].strip();
                int level = underline.startsWith("=") ? 1 : 2;
                String headingText = String.join("\n", content).strip();
                blocks.add(new Block(BlockType.HEADING,
                        headingText + "\n" + underline, level, headingText));
                i++;
                continue;
            }
            if (content.isEmpty()) {
                content.add(line.stripTrailing());
                i++;
            }
            blocks.add(new Block(BlockType.PARAGRAPH, String.join("\n", content).strip(), 0, null));
        }
        return blocks;
    }

    /**
     * 缩进代码行：4 个空格或制表符开头（与块级解析的判定一致）。
     *
     * <p>链接提取也要剔除这些行：代码示例里的链接不是文档的真实链接。
     *
     * @param line 单行文本
     * @return 是否属于缩进代码
     */
    static boolean isIndentedCodeLine(String line) {
        return line.startsWith("    ") || line.startsWith("\t");
    }

    static boolean isFenceClose(String line, char fenceChar, int fenceLength) {
        // 与开启围栏对称：关闭围栏最多 3 个前导空格；4+ 空格是围栏内的缩进代码示例
        int indent = 0;
        while (indent < line.length() && indent < 4 && line.charAt(indent) == ' ') {
            indent++;
        }
        if (indent > 3) {
            return false;
        }
        String stripped = line.substring(indent).stripTrailing();
        if (stripped.isEmpty() || stripped.charAt(0) != fenceChar) {
            return false;
        }
        int count = 0;
        while (count < stripped.length() && stripped.charAt(count) == fenceChar) {
            count++;
        }
        return count >= fenceLength && stripped.substring(count).isBlank();
    }

    private static boolean isTableStart(String[] lines, int index) {
        if (index + 1 >= lines.length || !lines[index].contains("|")) {
            return false;
        }
        String separator = lines[index + 1];
        // 分隔行也必须含 |：纯 --- 不是一列分隔行（否则 a | b + --- 会被吞成 TABLE+HR，
        // 而 CommonMark 是 Setext 标题）
        if (!separator.contains("|") || !TABLE_SEPARATOR.matcher(separator).matches()) {
            return false;
        }
        // GFM 还要求表头与分隔行单元格数一致：| a | b | + | --- | 不是表格（cmark 同判）
        return countCells(lines[index]) == countCells(separator);
    }

    /**
     * 统计表格行的单元格数：按未转义 {@code |} 切分，只丢弃首/尾管道产生的空段。
     *
     * <p>{@code \|} 是单元格内的转义竖线，不参与切分（反斜杠按奇偶配对，
     * {@code \\|} 仍是分隔符）。内部空单元格仍是一列（GFM 允许空表头格，
     * 如 {@code | | b |} 是两列）；仅行首/行尾的空段由外围管道产生、不构成列。
     *
     * @param row 表格行
     * @return 单元格数
     */
    private static int countCells(String row) {
        List<String> segments = new ArrayList<>();
        int start = 0;
        boolean escaped = false;
        for (int i = 0; i < row.length(); i++) {
            char value = row.charAt(i);
            if (escaped) {
                escaped = false;
            } else if (value == '\\') {
                escaped = true;
            } else if (value == '|') {
                segments.add(row.substring(start, i));
                start = i + 1;
            }
        }
        segments.add(row.substring(start));
        if (!segments.isEmpty() && segments.getFirst().isBlank()) {
            segments.removeFirst();
        }
        if (!segments.isEmpty() && segments.getLast().isBlank()) {
            segments.removeLast();
        }
        return segments.size();
    }

    /**
     * 表格行序列的终止条件：空行或另一个块级结构。
     *
     * <p>与 {@link #isBlockStart} 的区别是不含 Setext 判定：表格行后的 {@code ---}
     * 是水平线，不能把该表格行升级成 Setext 标题。
     */
    private static boolean endsTable(String[] lines, int index) {
        String line = lines[index];
        if (line.isBlank()) {
            return true;
        }
        return FENCE_START.matcher(line).matches()
                || HEADING.matcher(line).matches()
                || line.strip().startsWith("$$")
                || HORIZONTAL_RULE.matcher(line).matches()
                || line.stripLeading().startsWith(">")
                || LIST_ITEM.matcher(line).matches();
    }

    /**
     * 拼接缩进代码行：保留每行原文（含缩进），只丢弃块末尾的空行。
     */
    private static String joinCodeLines(List<String> lines) {
        int end = lines.size();
        while (end > 0 && lines.get(end - 1).isBlank()) {
            end--;
        }
        return String.join("\n", lines.subList(0, end));
    }

    /**
     * 块起始判定：段落收集遇到这些行即停止。
     *
     * <p>Setext 下划线不在此判定：它须在段落收集完成后整体升级（F-7-4），
     * 若提前作为块起始会把多行段落截成单行。
     */
    private static boolean isBlockStart(String[] lines, int index) {
        String line = lines[index];
        if (line.isBlank()) {
            return true;
        }
        Matcher heading = HEADING.matcher(line);
        if (FENCE_START.matcher(line).matches()
                || (heading.matches() && !heading.group(2).isBlank())) {
            return true;
        }
        if (line.strip().startsWith("$$") || HORIZONTAL_RULE.matcher(line).matches()) {
            return true;
        }
        return isTableStart(lines, index)
                || line.stripLeading().startsWith(">")
                || LIST_ITEM.matcher(line).matches();
    }

    private static int leadingSpaces(String line) {
        int count = 0;
        while (count < line.length()) {
            char value = line.charAt(count);
            if (value == ' ') {
                count++;
            } else if (value == '\t') {
                count += 4;
            } else {
                break;
            }
        }
        return count;
    }

    /**
     * 按标题构建 section；每个 section 继承 frontmatter 和标题路径元数据。
     */
    private static List<Section> buildSections(List<Block> blocks,
            String headingSeparator,
            Map<String, Object> inheritedMetadata,
            Map<String, Object> frontMatterMetadata) {
        Map<String, Object> base = new LinkedHashMap<>(inheritedMetadata);
        base.putAll(frontMatterMetadata);

        List<Section> sections = new ArrayList<>();
        List<Heading> headingPath = new ArrayList<>();
        List<Block> currentBlocks = new ArrayList<>();
        Map<String, Object> currentMetadata = new LinkedHashMap<>(base);

        for (Block block : blocks) {
            if (block.type() == BlockType.HEADING) {
                if (hasContent(currentBlocks)) {
                    sections.add(new Section(new LinkedHashMap<>(currentMetadata), currentBlocks));
                    currentBlocks = new ArrayList<>();
                } else {
                    // 仅标题的 section 不单独产出片段，但祖先标题文字不能丢：
                    // 保留层级更浅的标题块，让它们进入后续 section 的正文；
                    // 同级/更深的标题属于被替代的兄弟分支，直接丢弃。
                    currentBlocks.removeIf(existing -> existing.type() == BlockType.HEADING
                            && existing.headingLevel() >= block.headingLevel());
                }
                headingPath.removeIf(heading -> heading.level() >= block.headingLevel());
                headingPath.add(new Heading(block.headingLevel(), block.headingText()));

                currentMetadata = new LinkedHashMap<>(base);
                currentMetadata.put(FIELD_HEADING, block.headingText());
                currentMetadata.put(FIELD_HEADING_LEVEL, block.headingLevel());
                currentMetadata.put(FIELD_HEADING_PATH, headingPath.stream()
                        .map(Heading::text)
                        .collect(Collectors.joining(headingSeparator)));
                currentBlocks.add(block);
            } else {
                currentBlocks.add(block);
            }
        }
        if (hasContent(currentBlocks) || (!currentBlocks.isEmpty() && !sections.isEmpty())) {
            // 末尾仅标题的 section 也保留：它前面已有正文 section 时，
            // 标题文字（如 --- ... --- 被拒绝为 frontmatter 后的 Setext 正文）
            // 不进入任何后续 section 的 heading_path，丢弃就会静默丢内容。
            sections.add(new Section(currentMetadata, currentBlocks));
        }
        if (sections.isEmpty() && !blocks.isEmpty()) {
            // 纯标题文档：兜底整篇块，避免标题文字完全不入索引
            sections.add(new Section(currentMetadata, blocks));
        }
        return sections;
    }

    // 仅由标题构成、无非标题块的 section 不单独产出片段（标题文字仍进入后续 section 的 heading_path）
    private static boolean hasContent(List<Block> blocks) {
        return blocks.stream().anyMatch(block -> block.type() != BlockType.HEADING);
    }

    enum BlockType {
        HEADING,
        PARAGRAPH,
        LIST_ITEM,
        CODE,
        TABLE,
        QUOTE,
        CALLOUT,
        MATH,
        HR
    }

    record Block(BlockType type, String text, int headingLevel, String headingText) {
    }

    record Heading(int level, String text) {
    }

    record Section(Map<String, Object> metadata, List<Block> blocks) {
    }

    record ParsedDocument(List<Block> blocks, List<Section> sections) {
    }

    private record Parsed(String body, Map<String, Object> metadata) {
    }
}
