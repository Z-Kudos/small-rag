package com.smallrag.ragmcp.rag.chunking;

import org.springframework.ai.embedding.EmbeddingModel;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.regex.Pattern;

/**
 * 语义切分（段落感知 + 质心比较）。
 *
 * <p>切分流程：
 * <ol>
 * <li>先按空行把文本拆成段落——段落是最强的天然语义边界，段间无条件断开
 * （当前块不足 {@code minChars} 时才跨段合并，避免碎块，合并时保留空行）；</li>
 * <li>段内按句末标点拆句，句子向量与<b>当前块的累积质心</b>比较：
 * 余弦相似度低于阈值（语义转折）或合并后超长时断开。相比只比较相邻两句，
 * 质心比较对短句、过渡句的向量抖动更鲁棒；</li>
 * <li>末尾块低于 {@code minChars} 时回收合并到前一块，避免一句话大小的碎块。</li>
 * </ol>
 *
 * <p>段落边界在合并时被规范化为空行 {@code \n\n}；句子边界处的换行被归一化为空格
 * （只有句子内部的换行原样保留）。代价是入库时需要额外调用一次 Embedding 模型。
 * 当前作为 {@code MarkdownChunker.chunkSemantic} 中超长文本块的句子级回落处理器。
 *
 * @author zjk
 */
public final class SemanticTextChunker {

    /**
     * 段落边界：空行（可含空白字符）。
     */
    private static final Pattern PARAGRAPH_BOUNDARY = Pattern.compile("\\n\\s*\\n+");

    /**
     * 中英文句末标点、分号、省略号。英文句点要求后面跟（可选的）闭引号/闭括号与空白，
     * 避免把 3.14、example.com 这类内容误判为句子边界。
     * 换行不在此处理——段落切分先行，段内换行保留在句子文本中。
     */
    private static final Pattern SENTENCE_BOUNDARY = Pattern.compile(
            "(?<=[。！？!?；;…])|(?<=\\.)(?=[\"')\\]}”’」』】》〉）］｝]*\\s)");

    /**
     * 句末闭合引号/括号：判断是否需要补空格时先跳过。
     */
    private static final String CLOSING = "\"')]}”’」』】》〉）］｝";

    /**
     * 句首开启引号/括号：判断是否需要补空格时先跳过。
     */
    private static final String OPENING = "\"'([{“‘「『【《〈（［｛";

    /**
     * 其后接英文单词时应补空格的标点集合（含逗号、顿号、冒号，因此不是“句末标点”）。
     */
    private static final String SPACE_TRIGGER_PUNCTUATION = ".!?;:。！？；：…，、";

    /**
     * 常见英文缩写：句子切分后以此结尾的片段不构成句界，回并与后句。
     */
    private static final List<String> ABBREVIATIONS = List.of(
            "Dr.", "Mr.", "Mrs.", "Ms.", "Prof.", "Sr.", "Jr.", "St.",
            "vs.", "etc.", "e.g.", "i.e.", "Fig.", "fig.", "No.", "no.",
            "Vol.", "vol.", "approx.", "Approx.", "Inc.", "Ltd.", "Corp.");

    private SemanticTextChunker() {
    }

    /**
     * @param text           原文
     * @param embeddingModel 用于计算句子向量的模型
     * @param maxChars       单块最大长度（全宽字符当量，见 {@link TextWeights}）
     * @param minChars       单块目标最小长度（全宽字符当量），未达到时优先继续合并
     * @param threshold      相似度合并阈值（句子向量与当前块质心的余弦相似度，0~1）
     * @param batchSize      单次 Embedding 请求的句子数，必须为正数（F-6-5：与
     *                       {@link #embedAll} 同一契约，非正数显式拒绝、不再静默钳制）
     * @return 按原文顺序排列的语义分块
     * @throws IllegalArgumentException batchSize 小于 1
     */
    public static List<String> chunk(String text,
            EmbeddingModel embeddingModel,
            int maxChars,
            int minChars,
            double threshold,
            int batchSize) {
        if (text == null || text.isBlank()) {
            return List.of();
        }

        if (batchSize < 1) {
            throw new IllegalArgumentException("batchSize 必须 >= 1，当前值: " + batchSize);
        }
        // F-6-4：窗口下限归一化复用 ChunkWindow 单一来源，不再本地重写 Math.max(1, ...)
        int effectiveMax = ChunkWindow.normalizeSize(maxChars);
        int effectiveMin = Math.max(0, Math.min(minChars, effectiveMax));
        int effectiveBatch = batchSize;

        List<String> units = new ArrayList<>();
        List<Integer> paragraphOf = new ArrayList<>();
        List<String> paragraphs = splitParagraphs(text);
        for (int p = 0; p < paragraphs.size(); p++) {
            for (String sentence : splitSentences(paragraphs.get(p), effectiveMax)) {
                units.add(sentence);
                paragraphOf.add(p);
            }
        }
        if (units.isEmpty()) {
            return List.of();
        }
        if (units.size() == 1) {
            return List.of(units.get(0));
        }

        List<float[]> vectors = embedAll(embeddingModel, units, effectiveBatch);
        return merge(units, vectors, paragraphOf, effectiveMax, effectiveMin, threshold);
    }

    /**
     * 按空行拆分段落，保留段落内的换行结构。
     */
    private static List<String> splitParagraphs(String text) {
        List<String> paragraphs = new ArrayList<>();
        for (String paragraph : PARAGRAPH_BOUNDARY.split(text.strip())) {
            String stripped = paragraph.strip();
            if (!stripped.isEmpty()) {
                paragraphs.add(stripped);
            }
        }
        return paragraphs;
    }

    /**
     * 常见英文缩写：句子切分后以此结尾的片段不构成句界，回并与后句。
     *
     * <p>缩写必须从词首开始匹配：{@code piano.} 虽以 {@code no.} 结尾，但不是缩写。
     */
    private static boolean endsWithAbbreviation(StringBuilder unit) {
        for (String abbreviation : ABBREVIATIONS) {
            int offset = unit.length() - abbreviation.length();
            if (offset < 0 || !endsWith(unit, abbreviation)) {
                continue;
            }
            if (offset == 0 || !Character.isLetter(unit.charAt(offset - 1))) {
                return true;
            }
        }
        return false;
    }

    /**
     * 尾比对，避免 {@code unit.toString()} 全量拷贝。
     */
    private static boolean endsWith(CharSequence text, String suffix) {
        int offset = text.length() - suffix.length();
        if (offset < 0) {
            return false;
        }
        for (int i = 0; i < suffix.length(); i++) {
            if (text.charAt(offset + i) != suffix.charAt(i)) {
                return false;
            }
        }
        return true;
    }

    /**
     * 按句末标点拆分，并把超长句子硬切到 maxChars 以内。
     * 英文缩写（Dr. / e.g. 等）后的空白不视为句界，回并与后句。
     */
    private static List<String> splitSentences(String text, int maxChars) {
        String[] rawSentences = SENTENCE_BOUNDARY.split(text.strip());
        List<String> merged = new ArrayList<>();
        StringBuilder pending = null;
        for (String rawSentence : rawSentences) {
            String sentence = rawSentence == null ? "" : rawSentence.strip();
            if (sentence.isEmpty()) {
                continue;
            }
            if (pending != null) {
                // 补回切分处被丢弃的空格
                pending.append(' ').append(sentence);
            } else {
                pending = new StringBuilder(sentence);
            }
            if (!endsWithAbbreviation(pending)) {
                merged.add(pending.toString());
                pending = null;
            }
        }
        if (pending != null) {
            merged.add(pending.toString());
        }
        merged = reattachLeadingClosers(merged);

        List<String> units = new ArrayList<>();
        for (String sentence : merged) {
            if (TextWeights.weight(sentence) > maxChars) {
                units.addAll(TextChunker.chunk(sentence, maxChars, 0));
            } else {
                units.add(sentence);
            }
        }
        return units;
    }

    /**
     * 句首的闭引号/闭括号属于上一句：回挂到前一句末尾，
     * 否则合并空格会插在引号前（{@code Hi! "She} 而不是 {@code Hi!" She}）。
     *
     * <p>ASCII 单双引号既可开也可闭：只有此前还有未闭合的同种引号时才回挂，
     * 否则视为开引号（{@code He left. "Hello."} 不回挂）。缩写与所有格撇号
     * （{@code don't}、{@code students'}）不参与引号配对。
     */
    private static List<String> reattachLeadingClosers(List<String> sentences) {
        List<String> result = new ArrayList<>(sentences.size());
        int doubleQuotes = 0;
        int singleQuotes = 0;
        for (String sentence : sentences) {
            int closers = 0;
            // F-6-1：本轮已消耗计数——判定须用“扣减后”的未闭合数，否则连续两个歧义
            // 引号（如 ""）会都拿循环外快照判定、第二个被误当闭引号回挂
            int consumedDouble = 0;
            int consumedSingle = 0;
            while (closers < sentence.length()) {
                char value = sentence.charAt(closers);
                if (CLOSING.indexOf(value) < 0) {
                    break;
                }
                if (OPENING.indexOf(value) >= 0
                        && (value == '"' ? doubleQuotes - consumedDouble
                                : singleQuotes - consumedSingle) == 0) {
                    // 歧义引号：此前没有未闭合的同种引号，视为开引号
                    break;
                }
                closers++;
                if (value == '"') {
                    consumedDouble++;
                } else if (value == '\'') {
                    consumedSingle++;
                }
            }
            if (closers > 0 && !result.isEmpty()) {
                String head = sentence.substring(0, closers);
                result.set(result.size() - 1, result.get(result.size() - 1) + head);
                doubleQuotes = consumeClosers(head, '"', doubleQuotes);
                singleQuotes = consumeClosers(head, '\'', singleQuotes);
                String rest = sentence.substring(closers).strip();
                if (!rest.isEmpty()) {
                    result.add(rest);
                    doubleQuotes = unmatchedQuotes(rest, '"', doubleQuotes);
                    singleQuotes = unmatchedQuotes(rest, '\'', singleQuotes);
                }
            } else {
                result.add(sentence);
                doubleQuotes = unmatchedQuotes(sentence, '"', doubleQuotes);
                singleQuotes = unmatchedQuotes(sentence, '\'', singleQuotes);
            }
        }
        return result;
    }

    /**
     * 回挂的闭引号直接消耗未闭合计数。
     */
    private static int consumeClosers(String head, char quote, int unmatched) {
        int open = unmatched;
        for (int i = 0; i < head.length(); i++) {
            if (head.charAt(i) == quote) {
                open = Math.max(0, open - 1);
            }
        }
        return open;
    }

    /**
     * 更新未闭合 ASCII 引号计数：开引号 +1，闭引号 -1（不小于 0）。
     *
     * <p>单引号跳过缩写撇号（{@code don't}）与所有格撇号（{@code students'}）：
     * 后者在“前面是字母、后面是空白/末尾且没有未闭合开引号”时判定。
     */
    private static int unmatchedQuotes(CharSequence text, char quote, int unmatched) {
        int open = unmatched;
        for (int i = 0; i < text.length(); i++) {
            if (text.charAt(i) != quote) {
                continue;
            }
            if (quote == '\'' && isApostrophe(text, i, open)) {
                continue;
            }
            if (isOpeningQuote(text, i)) {
                open++;
            } else if (open > 0) {
                open--;
            }
        }
        return open;
    }

    /**
     * 撇号判定：词内（字母-撇号-字母）恒为撇号；所有格（字母-撇号-空白/末尾）
     * 仅在没有未闭合开引号时视为撇号，避免把真正的闭引号排除。
     */
    private static boolean isApostrophe(CharSequence text, int index, int unmatched) {
        if (index == 0 || !Character.isLetter(text.charAt(index - 1))) {
            return false;
        }
        if (index + 1 < text.length() && Character.isLetter(text.charAt(index + 1))) {
            return true;
        }
        return unmatched == 0
                && (index + 1 >= text.length() || Character.isWhitespace(text.charAt(index + 1)));
    }

    /**
     * 开引号：句首或前一个字符是空白/开括号。
     */
    private static boolean isOpeningQuote(CharSequence text, int index) {
        if (index == 0) {
            return true;
        }
        char previous = text.charAt(index - 1);
        return Character.isWhitespace(previous) || OPENING.indexOf(previous) >= 0;
    }

    /**
     * 分批计算句子向量。
     *
     * @param embeddingModel 向量模型
     * @param units          句子列表
     * @param batchSize      单批句子数，必须为正数
     * @return 与句子一一对应的向量
     * @throws IllegalArgumentException batchSize 小于 1（避免死循环 / 空批请求）
     * @throws IllegalStateException    返回的向量数量/维度与输入不一致
     */
    public static List<float[]> embedAll(EmbeddingModel embeddingModel, List<String> units, int batchSize) {
        if (batchSize < 1) {
            throw new IllegalArgumentException("batchSize 必须 >= 1，当前值: " + batchSize);
        }
        List<float[]> vectors = new ArrayList<>(units.size());
        int expectedDimension = -1;
        for (int from = 0; from < units.size(); from += batchSize) {
            int to = Math.min(units.size(), from + batchSize);
            List<float[]> batch = embeddingModel.embed(units.subList(from, to));
            if (batch == null || batch.size() != to - from) {
                throw new IllegalStateException("语义切分失败：Embedding 返回的向量数量与句子数量不一致");
            }
            for (float[] vector : batch) {
                if (vector == null) {
                    throw new IllegalStateException("语义切分失败：Embedding 返回了空向量");
                }
                if (vector.length == 0) {
                    // 零长度向量会让 expectedDimension=0 并让 cosine 恒为 0：整篇静默退化为逐句切块
                    throw new IllegalStateException("语义切分失败：Embedding 返回了零长度向量");
                }
                if (expectedDimension < 0) {
                    expectedDimension = vector.length;
                } else if (vector.length != expectedDimension) {
                    // 维度不一致时 cosine 会静默返回 0，整篇退化为逐句切块：必须在入口报错
                    throw new IllegalStateException("语义切分失败：Embedding 返回的向量维度不一致，期望维度="
                            + expectedDimension + "，实际维度=" + vector.length);
                }
            }
            vectors.addAll(batch);
        }
        return vectors;
    }

    /**
     * 合并句子为块：段间强边界 + 段内质心比较。
     */
    private static List<String> merge(List<String> units,
            List<float[]> vectors,
            List<Integer> paragraphOf,
            int maxChars,
            int minChars,
            double threshold) {
        List<String> chunks = new ArrayList<>();
        // 每块被切出时与下一块之间真实的连接符（空格 / 空串 / 空行），供尾块回收复用
        List<String> separators = new ArrayList<>();
        StringBuilder current = new StringBuilder(units.get(0));
        double currentWeight = TextWeights.weight(units.get(0));
        float[] centroidSum = vectors.get(0).clone();
        int currentParagraph = paragraphOf.get(0);

        for (int i = 1; i < units.size(); i++) {
            String next = units.get(i);
            int paragraph = paragraphOf.get(i);
            boolean paragraphBreak = paragraph != currentParagraph;
            boolean spaceBeforeNext = !paragraphBreak && needsSpace(current, next);
            String separator = paragraphBreak ? "\n\n" : (spaceBeforeNext ? " " : "");
            double separatorWeight = paragraphBreak
                    ? TextWeights.weight("\n\n")
                    : (spaceBeforeNext ? TextWeights.NARROW : 0d);
            double nextWeight = TextWeights.weight(next);
            boolean exceedsMax = currentWeight + separatorWeight + nextWeight > maxChars;
            boolean semanticBreak = !paragraphBreak
                    && currentWeight >= minChars
                    && cosine(centroidSum, vectors.get(i)) < threshold;

            if (exceedsMax || (paragraphBreak && currentWeight >= minChars) || semanticBreak) {
                chunks.add(current.toString());
                separators.add(separator);
                current = new StringBuilder(next);
                currentWeight = nextWeight;
                centroidSum = vectors.get(i).clone();
            } else {
                if (paragraphBreak) {
                    // 跨段合并（前一块不足 minChars）：保留段落间的空行
                    current.append("\n\n");
                } else if (spaceBeforeNext) {
                    current.append(' ');
                }
                current.append(next);
                currentWeight += separatorWeight + nextWeight;
                for (int d = 0; d < centroidSum.length; d++) {
                    centroidSum[d] += vectors.get(i)[d];
                }
            }
            currentParagraph = paragraph;
        }

        if (!current.isEmpty()) {
            chunks.add(current.toString());
        }
        return mergeTail(chunks, separators, maxChars, minChars);
    }

    /**
     * 尾块回收：最后一块低于 minChars 且与前一块合并不超限时并回去，
     * 避免一句话大小的碎块单独入库。合并使用两块之间真实的连接符，
     * 而不是无条件插入空行。
     */
    private static List<String> mergeTail(List<String> chunks,
            List<String> separators,
            int maxChars,
            int minChars) {
        if (minChars <= 0 || chunks.size() < 2) {
            return chunks;
        }
        String last = chunks.get(chunks.size() - 1);
        if (TextWeights.weight(last) >= minChars) {
            return chunks;
        }
        String previous = chunks.get(chunks.size() - 2);
        // 不变量：separators 与“已切出的块”一一对应，第 i 个元素是块 i 与块 i+1 的真实连接符；
        // 因此最后一块的连接符就是 separators 的最后一个元素。
        String separator = separators.get(separators.size() - 1);
        if (TextWeights.weight(previous) + TextWeights.weight(separator) + TextWeights.weight(last) > maxChars) {
            return chunks;
        }
        List<String> merged = new ArrayList<>(chunks.subList(0, chunks.size() - 2));
        merged.add(previous + separator + last);
        return merged;
    }

    /**
     * 线性插值百分位数：用于分位数断点模式（替代绝对相似度阈值）。
     */
    static double percentile(List<Double> values, double p) {
        if (values == null || values.isEmpty()) {
            return Double.NaN;
        }
        List<Double> sorted = new ArrayList<>(values);
        Collections.sort(sorted);
        if (sorted.size() == 1 || p <= 0d) {
            return sorted.get(0);
        }
        if (p >= 1d) {
            return sorted.get(sorted.size() - 1);
        }
        double pos = p * (sorted.size() - 1);
        int lo = (int) Math.floor(pos);
        int hi = Math.min(sorted.size() - 1, lo + 1);
        return sorted.get(lo) + (sorted.get(hi) - sorted.get(lo)) * (pos - lo);
    }

    /**
     * 余弦相似度。
     *
     * <p>这是纯数学函数：输入为 null、空向量或维度不一致时返回 0 作为兜底，
     * 调用方需先校验维度（批量入口 {@link #embedAll} 已校验同批维度一致）。
     *
     * @param left  左向量
     * @param right 右向量
     * @return 余弦相似度；无法计算时为 0
     */
    public static double cosine(float[] left, float[] right) {
        if (left == null || right == null || left.length == 0 || left.length != right.length) {
            return 0d;
        }
        double dot = 0d;
        double leftNorm = 0d;
        double rightNorm = 0d;
        for (int i = 0; i < left.length; i++) {
            // 显式拓宽一个操作数：float × float 先按 float 舍入再累加，double 累加器就失去意义
            dot += (double) left[i] * right[i];
            leftNorm += (double) left[i] * left[i];
            rightNorm += (double) right[i] * right[i];
        }
        if (leftNorm == 0d || rightNorm == 0d) {
            return 0d;
        }
        return dot / (Math.sqrt(leftNorm) * Math.sqrt(rightNorm));
    }

    /**
     * 中文句子直接拼接；英文句子之间补一个空格。
     *
     * <p>紧邻边界两侧都是 CJK 宽字符（含标点与引号）时不补空格；否则先跳过
     * 左端的闭引号/闭括号与右端的开引号/开括号再判断，因此
     * {@code He said "Hi."} 与下一句之间仍会补空格；中文标点后接英文
     * （{@code 你好。Hello}）同样补空格。
     *
     * <p>包级可见以便直接锁定代理对边界：通过 {@code chunk} 很难构造出“块尾恰为增补平面
     * 宽字符、下一句为英文且仍有空间”的输入。
     */
    static boolean needsSpace(CharSequence current, String next) {
        if (current.isEmpty() || next.isEmpty()) {
            return false;
        }
        // 先按紧邻边界判断：甲。「Hello 的 。与「都是 CJK，不得插空格
        if (TextWeights.isWide(Character.codePointBefore(current, current.length()))
                && TextWeights.isWide(Character.codePointAt(next, 0))) {
            return false;
        }
        int leftIndex = current.length() - 1;
        while (leftIndex >= 0 && CLOSING.indexOf(current.charAt(leftIndex)) >= 0) {
            leftIndex--;
        }
        int rightIndex = 0;
        while (rightIndex < next.length() && OPENING.indexOf(next.charAt(rightIndex)) >= 0) {
            rightIndex++;
        }
        if (leftIndex < 0 || rightIndex >= next.length()) {
            return false;
        }
        char left = current.charAt(leftIndex);
        char right = next.charAt(rightIndex);
        // 左边界可能是增补平面字符的低代理项：按码点回退，否则孤立低代理项会被判成窄字符
        int leftCodePoint = Character.codePointBefore(current, leftIndex + 1);
        int rightCodePoint = Character.codePointAt(next, rightIndex);
        if (TextWeights.isWide(leftCodePoint) && TextWeights.isWide(rightCodePoint)) {
            // 两个 CJK 字符之间不补空格
            return false;
        }
        if (!TextWeights.isAsciiWordChar(right)) {
            return false;
        }
        return TextWeights.isAsciiWordChar(left)
                || TextWeights.isWide(leftCodePoint)
                || SPACE_TRIGGER_PUNCTUATION.indexOf(left) >= 0;
    }
}
