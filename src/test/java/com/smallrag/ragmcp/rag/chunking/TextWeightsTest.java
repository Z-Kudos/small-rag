package com.smallrag.ragmcp.rag.chunking;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * @author zjk
 */
class TextWeightsTest {

    @Test
    void bmpUnchanged() {
        assertThat(TextWeights.weight("汉")).isEqualTo(1.0);
        assertThat(TextWeights.weight("a")).isEqualTo(0.25);
    }

    @Test
    void supplementaryCjkCountsAsWide() {
        // U+20000（CJK 统一表意扩展 B）在增补平面，UTF-16 为代理对
        assertThat(TextWeights.weight("\uD840\uDC00")).isEqualTo(1.0);
    }

    @Test
    void supplementaryPlaneWideRangesCountAsWide() {
        // 与 BMP 对应字符一致：かな補充 U+1B000、Tangut U+17000、囲み ideographic supplement U+1F200
        assertThat(TextWeights.weight(Character.toString(0x1B000))).isEqualTo(1.0);
        assertThat(TextWeights.weight(Character.toString(0x17000))).isEqualTo(1.0);
        assertThat(TextWeights.weight(Character.toString(0x1F200))).isEqualTo(1.0);
    }

    @Test
    void emojiKeepsSurrogatePairWeight() {
        // 非宽增补码点保留原代理对语义 0.5
        assertThat(TextWeights.weight("😀")).isEqualTo(0.5);
    }

    @Test
    void hangulJamoCountsAsWide() {
        assertThat(TextWeights.weight("\u1100")).isEqualTo(1.0);
    }

    @Test
    void fitCharsRespectsCodePoints() {
        String text = "a😀b"; // 0.25 + 0.5 + 0.25

        assertThat(TextWeights.fitChars(text, 0.5)).isEqualTo(1);  // 只放得下 'a'，不切断 emoji
        assertThat(TextWeights.fitChars(text, 0.75)).isEqualTo(3); // 'a' + emoji
        assertThat(TextWeights.fitChars(text, 1.0)).isEqualTo(4);

        // 增补平面 CJK 权重 1.0：预算 0.5 一个字符都放不下
        assertThat(TextWeights.fitChars("\uD840\uDC00", 0.5)).isZero();
        assertThat(TextWeights.fitChars("\uD840\uDC00", 1.0)).isEqualTo(2);

        // 任何预算下都不得返回代理对中间的位置
        for (double maxWeight : new double[] {0.25d, 0.5d, 0.75d, 1.0d}) {
            assertThat(TextWeights.fitChars(text, maxWeight))
                    .as("fitChars(%s) 不得切断代理对", maxWeight)
                    .isNotEqualTo(2);
        }
    }

    @Test
    void fitCharsBeforeRespectsCodePoints() {
        String text = "😀a";

        assertThat(TextWeights.fitCharsBefore(text, text.length(), 0.25)).isEqualTo(2);
        assertThat(TextWeights.fitCharsBefore(text, text.length(), 0.5)).isEqualTo(2);
        assertThat(TextWeights.fitCharsBefore(text, text.length(), 0.75)).isZero();

        // 任何预算下都不得返回代理对中间的位置
        for (double maxWeight : new double[] {0.25d, 0.5d, 0.75d}) {
            assertThat(TextWeights.fitCharsBefore(text, text.length(), maxWeight))
                    .as("fitCharsBefore(%s) 不得切断代理对", maxWeight)
                    .isNotEqualTo(1);
        }
    }

    @Test
    void fitCharsBeforeClampsMidSurrogateEndIndex() {
        String text = "😀a";

        // endIndex=1 落在代理对中间：入口钳制到 0，任何预算（含 0）都不得返回 1
        for (double maxWeight : new double[] {0d, 0.1d, 0.25d, 0.5d, 1.0d}) {
            assertThat(TextWeights.fitCharsBefore(text, 1, maxWeight))
                    .as("fitCharsBefore(endIndex=1, %s)", maxWeight)
                    .isZero();
        }
        // 合法 endIndex（含代理对末尾）的语义不变：预算 0.5 恰好容纳 emoji，返回 0
        assertThat(TextWeights.fitCharsBefore(text, 2, 0.5)).isZero();
        assertThat(TextWeights.fitCharsBefore(text, text.length(), 0.75)).isZero();
    }

    @Test
    void fitCharsBeforeClampsNegativeEndIndex() {
        assertThat(TextWeights.fitCharsBefore("abc", -5, 1.0)).isZero();
        assertThat(TextWeights.fitCharsBefore("abc", -5, 0d)).isZero();
        assertThat(TextWeights.fitCharsBefore(null, -5, 1.0)).isZero();
    }

    @Test
    void fitCharsBeforeNullTextReturnsZeroLikeFitChars() {
        // 没有文本就没有可返回的下标：与 fitChars(null, ...) 一致返回 0，
        // 而不是把调用方的 endIndex 原样返回成看似有效的下标
        assertThat(TextWeights.fitCharsBefore(null, 100, 1.0)).isZero();
        assertThat(TextWeights.fitCharsBefore(null, 100, 0d)).isZero();
    }

    @Test
    void fitCharsFromMidSurrogateMatchesSubstring() {
        String text = "😀abc"; // emoji 0.5 + 三个窄字符

        // from=1 落在代理对中间：返回值相对调用方传入的 from，
        // 必须与对 substring(from) 计数一致（Javadoc 的等价承诺）
        for (double maxWeight : new double[] {0.25d, 0.5d, 0.75d, 1.0d}) {
            assertThat(TextWeights.fitChars(text, 1, maxWeight))
                    .as("fitChars(from=1, %s)", maxWeight)
                    .isEqualTo(TextWeights.fitChars(text.substring(1), maxWeight));
        }
        // 已对齐的入口语义不变
        assertThat(TextWeights.fitChars(text, 0, 0.75)).isEqualTo(3);
        assertThat(TextWeights.fitChars(text, 2, 0.25)).isEqualTo(1);
    }

    @Test
    void halfwidthFormsWeighHalfOfFullwidth() {
        // 半角形式是全宽字符的一半宽度：半角片假名 0.5（全角假名 1.0）
        assertThat(TextWeights.weight("\uFF71")).isEqualTo(0.5);
        // 半角谚文填充符与半角谚文字母
        assertThat(TextWeights.weight("\uFFA0")).isEqualTo(0.5);
        assertThat(TextWeights.weight("\uFFDC")).isEqualTo(0.5);
    }

    @Test
    void halfwidthSymbolsWeighHalf() {
        // U+FFE8–FFEE（East Asian Width = H）也是半角形式
        assertThat(TextWeights.weight("\uFFE8")).isEqualTo(0.5);
        assertThat(TextWeights.weight("\uFFEE")).isEqualTo(0.5);
        // 区间外仍是窄字符
        assertThat(TextWeights.weight("\uFFE7")).isEqualTo(0.25);
        assertThat(TextWeights.weight("\uFFEF")).isEqualTo(0.25);
    }

    @Test
    void wideFormsAndExtendedRangesAreWide() {        // 全角形式只保留 0xFF01–0xFF60 与 0xFFE0–0xFFE6
        assertThat(TextWeights.weight("\uFF01")).isEqualTo(1.0);
        assertThat(TextWeights.weight("\uFF60")).isEqualTo(1.0);
        assertThat(TextWeights.weight("\uFFE0")).isEqualTo(1.0);
        assertThat(TextWeights.weight("\uFFE6")).isEqualTo(1.0);
        // 半角片假名/谚文不再计为全宽，而是全宽的一半
        assertThat(TextWeights.weight("\uFF61")).isEqualTo(0.5);
        assertThat(TextWeights.weight("\uFF9F")).isEqualTo(0.5);
        assertThat(TextWeights.weight("\uFFA0")).isEqualTo(0.5);
        // 补充的宽字符区
        assertThat(TextWeights.weight("\uFE10")).isEqualTo(1.0);
        assertThat(TextWeights.weight("\uFE19")).isEqualTo(1.0);
        assertThat(TextWeights.weight("\uFE30")).isEqualTo(1.0);
        assertThat(TextWeights.weight("\uFE4F")).isEqualTo(1.0);
        assertThat(TextWeights.weight("\uA000")).isEqualTo(1.0);
        assertThat(TextWeights.weight("\uA4CF")).isEqualTo(1.0);
        assertThat(TextWeights.weight("\uA960")).isEqualTo(1.0);
        assertThat(TextWeights.weight("\uA97F")).isEqualTo(1.0);
        assertThat(TextWeights.weight("\uD7B0")).isEqualTo(1.0);
        assertThat(TextWeights.weight("\uD7FF")).isEqualTo(1.0);
    }

    @Test
    void nullAndEmptyTextWeighZero() {
        assertThat(TextWeights.weight(null)).isZero();
        assertThat(TextWeights.weight("")).isZero();
    }

    @Test
    void fitCharsRejectsOutOfRangeAndNonPositiveBudget() {
        String text = "abc";

        assertThat(TextWeights.fitChars(null, 1)).isZero();
        assertThat(TextWeights.fitChars(text, -1)).isZero();
        assertThat(TextWeights.fitChars(text, text.length(), 1)).isZero();
        assertThat(TextWeights.fitChars(text, 0)).isZero();
        assertThat(TextWeights.fitChars(text, 1, -0.5)).isZero();
        assertThat(TextWeights.fitChars(text, 1, 0)).isZero();
    }

    @Test
    void fitCharsBeforeClampsEndIndexAboveLength() {
        String text = "😀a"; // 0.5 + 0.25

        // 超长 endIndex 先钳制到 text.length()，语义与合法末尾一致
        assertThat(TextWeights.fitCharsBefore(text, 100, 0.75)).isZero();
        assertThat(TextWeights.fitCharsBefore(text, 100, 0.5)).isEqualTo(2);
        assertThat(TextWeights.fitCharsBefore(text, 100, 0.25)).isEqualTo(2);
    }

    @Test
    void tangutSupplementAndIterationMarksAreWide() {
        // F-6-3（行为变更）：Tangut Supplement（U+18D00–U+18D08）与 U+16FE0–U+16FE4
        // 均为 East Asian Width=W，须计全宽 1.0；旧区间止于 U+18CFF 会落到代理对 0.5
        assertThat(TextWeights.weight(new String(Character.toChars(0x18D00)))).isEqualTo(1.0d);
        assertThat(TextWeights.weight(new String(Character.toChars(0x18D08)))).isEqualTo(1.0d);
        assertThat(TextWeights.weight(new String(Character.toChars(0x16FE0)))).isEqualTo(1.0d);
        assertThat(TextWeights.weight(new String(Character.toChars(0x16FE4)))).isEqualTo(1.0d);
    }

    @Test
    void fitCharsFromOffsetMatchesSubstring() {
        String full = "abc 向量数据库 def，长文本内容";

        // 非零 offset 与先截子串再算等价（码点对齐不因起点偏移而漂移）
        for (double maxWeight : new double[] { 0.5d, 1d, 2.5d, 4d, 100d }) {
            assertThat(TextWeights.fitChars(full, 3, maxWeight))
                    .isEqualTo(TextWeights.fitChars(full.substring(3), maxWeight));
        }
    }
}
