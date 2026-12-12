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
}
