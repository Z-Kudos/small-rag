package com.smallrag.ragmcp.rag.chunking;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.regex.Matcher;

import com.smallrag.ragmcp.rag.chunking.MarkdownDocumentParser.Block;

import static com.smallrag.ragmcp.rag.chunking.MarkdownDocumentParser.FENCE_START;
import static com.smallrag.ragmcp.rag.chunking.MarkdownDocumentParser.isFenceClose;

/**
 * 超长 Markdown 块拆分：围栏代码、表格、数学块与通用行组分片。
 *
 * <p>从 {@link MarkdownChunker} 拆出的纯文本切分层，只处理单个超长 {@link Block}，
 * 不涉及分节、合并与 Embedding；每个片段尽量补齐围栏或表头，保持 Markdown 结构完整。
 *
 * @author zjk
 */
final class OversizedBlockSplitter {

    /**
     * 超长文本块回落到递归切分时使用的分隔符。
     */
    private static final List<String> TEXT_SEPARATORS = List.of(
            "\n\n", "\n", "。", "！", "？", "；", "…",
            ". ", "! ", "? ", "; ", "，", ", ", " ");

    private OversizedBlockSplitter() {
    }

    /**
     * @param block   待拆分块
     * @param maxChars 单块最大字符数（全宽当量）
     * @param overlap  相邻片段重叠（全宽当量，仅普通文本回落生效）
     * @return 拆分后的文本片段；未超长时返回原块文本
     */
    static List<String> split(Block block, int maxChars, int overlap) {
        if (TextWeights.weight(block.text()) <= maxChars) {
            return List.of(block.text());
        }
        return switch (block.type()) {
            case CODE -> splitFenced(block.text(), maxChars);
            case MATH -> splitMath(block.text(), maxChars);
            case TABLE -> splitTable(block.text(), maxChars);
            default -> RecursiveTextChunker.chunk(block.text(), maxChars, overlap, TEXT_SEPARATORS);
        };
    }

    /**
     * 表格按行切分；每个片段都重复表头（含分隔行），避免切片脱离列语义。
     * 表头本身超长时回退到按行切分。
     */
    private static List<String> splitTable(String text, int maxChars) {
        String[] lines = text.split("\n", -1);
        if (lines.length < 3) {
            return splitLines(text, maxChars);
        }
        String header = lines[0] + "\n" + lines[1];
        double budget = maxChars - TextWeights.weight(header) - 1;
        if (budget <= 0) {
            return splitLines(text, maxChars);
        }
        if (budget < 1) {
            // 预算不足 1 个当量时硬切必然超出小数预算：改用完整上限按行切分
            return splitLines(text, maxChars);
        }
        List<String> groups = groupLines(Arrays.asList(lines).subList(2, lines.length), budget);
        List<String> pieces = new ArrayList<>(groups.size());
        for (String group : groups) {
            pieces.add(header + "\n" + group);
        }
        return pieces;
    }

    /**
     * fenced code 按行切分；每个片段都补回围栏标记（含语言标注），
     * 保持代码块语法完整。缩进代码或无围栏时回退到按行切分。
     */
    private static List<String> splitFenced(String text, int maxChars) {
        String[] lines = text.split("\n", -1);
        if (lines.length < 3) {
            return splitLines(text, maxChars);
        }
        Matcher open = FENCE_START.matcher(lines[0]);
        String last = lines[lines.length - 1];
        if (!open.matches()
                || !isFenceClose(last, open.group(1).charAt(0), open.group(1).length())) {
            return splitLines(text, maxChars);
        }
        String fence = open.group(1);
        String opening = fence + open.group(2);
        double budget = maxChars - TextWeights.weight(opening) - TextWeights.weight(fence) - 0.5;
        if (budget <= 0) {
            return splitLines(text, maxChars);
        }
        if (budget < 1) {
            // 预算不足 1 个当量时硬切必然超出小数预算：改用完整上限按行切分
            return splitLines(text, maxChars);
        }
        List<String> groups = groupLines(
                Arrays.asList(lines).subList(1, lines.length - 1), budget);
        List<String> pieces = new ArrayList<>(groups.size());
        for (String group : groups) {
            pieces.add(wrapFence(opening, fence, group));
        }
        return pieces;
    }

    private static String wrapFence(String opening, String fence, String content) {
        return opening + "\n" + content + "\n" + fence;
    }

    /**
     * 数学块按行切分；每个片段补回 $$ 围栏。单行或非围栏形态回退到按行切分。
     */
    private static List<String> splitMath(String text, int maxChars) {
        String[] lines = text.split("\n", -1);
        if (lines.length < 3
                || !"$$".equals(lines[0].strip())
                || !"$$".equals(lines[lines.length - 1].strip())) {
            return splitLines(text, maxChars);
        }
        double budget = maxChars - 1.5;
        if (budget <= 0) {
            return splitLines(text, maxChars);
        }
        if (budget < 1) {
            // 预算不足 1 个当量时硬切必然超出小数预算：改用完整上限按行切分
            return splitLines(text, maxChars);
        }
        List<String> groups = groupLines(
                Arrays.asList(lines).subList(1, lines.length - 1), budget);
        List<String> pieces = new ArrayList<>(groups.size());
        for (String group : groups) {
            pieces.add("$$\n" + group + "\n$$");
        }
        return pieces;
    }

    /**
     * 通用按行切分：单行仍超长时再按字符硬切。
     */
    private static List<String> splitLines(String text, int maxChars) {
        return groupLines(Arrays.asList(text.split("\n", -1)), maxChars);
    }

    /**
     * 把行列表按预算分组；单行超预算时按字符硬切，保证每片不超过预算。
     *
     * <p>用显式 {@code hasLine} 判断组内是否已有行（而非 {@code StringBuilder.isEmpty()}），
     * 纯空行组不会被丢弃。
     */
    private static List<String> groupLines(List<String> lines, double budget) {
        List<String> groups = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        double currentWeight = 0d;
        boolean hasLine = false;
        for (String line : lines) {
            double lineWeight = TextWeights.weight(line);
            if (lineWeight > budget) {
                if (hasLine) {
                    groups.add(current.toString());
                    current = new StringBuilder();
                    currentWeight = 0d;
                    hasLine = false;
                }
                groups.addAll(TextChunker.chunk(line, Math.max(1, (int) budget), 0));
                continue;
            }
            if (hasLine && currentWeight + TextWeights.NARROW + lineWeight > budget) {
                groups.add(current.toString());
                current = new StringBuilder();
                currentWeight = 0d;
                hasLine = false;
            }
            if (hasLine) {
                current.append('\n');
                currentWeight += TextWeights.NARROW;
            }
            current.append(line);
            currentWeight += lineWeight;
            hasLine = true;
        }
        if (hasLine) {
            groups.add(current.toString());
        }
        return groups;
    }
}
