package com.smallrag.ragmcp.rag.chunking;

import java.util.ArrayList;
import java.util.List;

/**
 * 递归字符切分。
 *
 * <p>按分隔符列表的优先级依次尝试：先用最粗的边界（段落），再把仍然超长的片段
 * 交给下一级分隔符（换行、句号、逗号……），最后才按字符数硬切。相比固定长度切分，
 * 它更不容易把一个完整句子或段落从中间截断。长度按 {@link TextWeights}
 * 全宽字符当量计量。
 *
 * @author zjk
 */
public final class RecursiveTextChunker {

    private RecursiveTextChunker() {
    }

    /**
     * @param text       原文
     * @param size       目标分块大小（全宽字符当量）
     * @param overlap    相邻分块重叠（全宽字符当量）：负值视为 0，不小于 size 时回落到 size/10
     * @param separators 分隔符优先级列表，从粗到细
     * @return 按原文顺序排列的分块；空文本返回空列表
     */
    public static List<String> chunk(String text, int size, int overlap, List<String> separators) {
        if (text == null || text.isBlank()) {
            return List.of();
        }

        int effectiveSize = ChunkWindow.normalizeSize(size);
        int effectiveOverlap = ChunkWindow.normalizeOverlap(effectiveSize, overlap);

        String normalized = text.strip();
        if (TextWeights.weight(normalized) <= effectiveSize) {
            return List.of(normalized);
        }

        List<String> effectiveSeparators = separators == null ? List.of() : separators;
        List<String> pieces = splitHierarchical(normalized, effectiveSeparators, effectiveSize);
        return merge(pieces, effectiveSize, effectiveOverlap);
    }

    /**
     * 递归拆分：命中分隔符就按它拆，超长片段继续用更细的分隔符拆。
     */
    private static List<String> splitHierarchical(String text, List<String> separators, int size) {
        if (TextWeights.weight(text) <= size) {
            return List.of(text);
        }

        for (int i = 0; i < separators.size(); i++) {
            String separator = separators.get(i);
            if (separator == null || separator.isEmpty() || !text.contains(separator)) {
                continue;
            }

            List<String> parts = splitKeepingSeparator(text, separator);
            if (parts.size() <= 1) {
                continue;
            }

            List<String> result = new ArrayList<>();
            List<String> remaining = separators.subList(i + 1, separators.size());
            for (String part : parts) {
                if (TextWeights.weight(part) > size) {
                    result.addAll(splitHierarchical(part, remaining, size));
                } else {
                    result.add(part);
                }
            }
            return result;
        }

        // 所有分隔符都无法再拆：按字符数硬切并保留全部字符（含前导空白）
        return hardSplitPreserving(text, size);
    }

    /**
     * 按字面量分隔符拆分，并把分隔符保留在前一个片段末尾，避免丢失换行/标点。
     * 纯空白片段并入前一片段而不是丢弃，保证拼接后可还原原文（除 strip 归一化外）。
     */
    private static List<String> splitKeepingSeparator(String text, String separator) {
        List<String> parts = new ArrayList<>();
        int from = 0;
        int index;
        while ((index = text.indexOf(separator, from)) >= 0) {
            int to = index + separator.length();
            addPart(parts, text.substring(from, to));
            from = to;
        }
        if (from < text.length()) {
            addPart(parts, text.substring(from));
        }
        return parts;
    }

    /**
     * 把细碎片段合并到目标大小以内，并给相邻块保留 overlap（全宽当量）的重叠。
     *
     * <p>纯空白片段先并入相邻非空片段（见 {@link #attachBlankPieces(List)}）：
     * 既不丢弃字符，也不会产出纯空白块或让空白无条件撑破 size。
     */
    private static List<String> merge(List<String> pieces, int size, int overlap) {
        List<String> merged = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        double currentWeight = 0d;

        for (String piece : attachBlankPieces(pieces)) {
            double pieceWeight = TextWeights.weight(piece);
            if (pieceWeight > size) {
                // 空白前缀 + 片段超过 size（或上游兜底失败）：保留全部字符地硬切
                if (!current.isEmpty()) {
                    merged.add(current.toString());
                    current = new StringBuilder();
                    currentWeight = 0d;
                }
                merged.addAll(hardSplitPreserving(piece, size));
                continue;
            }

            if (current.isEmpty()) {
                current.append(piece);
                currentWeight = pieceWeight;
                continue;
            }

            if (currentWeight + pieceWeight <= size) {
                current.append(piece);
                currentWeight += pieceWeight;
                continue;
            }

            // F-6-6：断块时只做一次 toString()，落块与取 overlap 尾部共用同一文本
            String currentText = current.toString();
            merged.add(currentText);
            String tail = overlap > 0
                    ? currentText.substring(
                            TextWeights.fitCharsBefore(currentText, currentText.length(), overlap))
                    : "";
            String next = tail + piece;
            if (TextWeights.weight(next) > size) {
                next = next.substring(TextWeights.fitCharsBefore(next, next.length(), size));
            }
            current = new StringBuilder(next);
            currentWeight = TextWeights.weight(next);
        }

        if (!current.isEmpty()) {
            merged.add(current.toString());
        }
        return merged;
    }

    /**
     * 把纯空白片段并入相邻非空片段：空白前置于下一个片段，尾部空白追加到最后一个。
     *
     * <p>拼接顺序与字符完全不变，但 merge 只需处理非空片段，空白不会单独成块，
     * 也不会绕过大小检查。
     */
    private static List<String> attachBlankPieces(List<String> pieces) {
        List<String> units = new ArrayList<>(pieces.size());
        StringBuilder pendingBlank = new StringBuilder();
        for (String rawPiece : pieces) {
            String piece = rawPiece == null ? "" : rawPiece;
            if (piece.isBlank()) {
                pendingBlank.append(piece);
                continue;
            }
            units.add(pendingBlank + piece);
            pendingBlank.setLength(0);
        }
        if (!pendingBlank.isEmpty()) {
            if (units.isEmpty()) {
                units.add(pendingBlank.toString());
            } else {
                int last = units.size() - 1;
                units.set(last, units.get(last) + pendingBlank);
            }
        }
        return units;
    }

    /**
     * 按 size 硬切并保留全部字符（含空白）：{@link TextChunker#chunk} 会 strip，
     * 不能用于携带前导空白的片段。
     */
    private static List<String> hardSplitPreserving(String text, int size) {
        List<String> parts = new ArrayList<>();
        int from = 0;
        while (from < text.length()) {
            int take = TextWeights.fitChars(text, from, size);
            if (take <= 0) {
                // 预算不足一个码点（size 至少为 1）：至少前进一个码点，避免死循环
                take = Character.charCount(text.codePointAt(from));
            }
            parts.add(text.substring(from, from + take));
            from += take;
        }
        return parts;
    }

    /**
     * 加入片段；纯空白片段并入前一片段，避免丢弃分隔符。
     * 没有前一片段时（理论上仅在文本以分隔符开头时出现）保留原样。
     */
    private static void addPart(List<String> parts, String value) {
        if (value == null || value.isEmpty()) {
            return;
        }
        if (!value.isBlank() || parts.isEmpty()) {
            parts.add(value);
            return;
        }
        int last = parts.size() - 1;
        parts.set(last, parts.get(last) + value);
    }
}
