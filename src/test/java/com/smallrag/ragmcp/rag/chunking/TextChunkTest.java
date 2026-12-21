package com.smallrag.ragmcp.rag.chunking;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * @author zjk
 */
class TextChunkTest {

    @Test
    void metadataMapIsShallowlyImmutableAndOrdered() {
        // 只冻结顶层 Map：嵌套值不做防御性拷贝（见 TextChunk Javadoc）
        Map<String, Object> source = new LinkedHashMap<>();
        source.put("b", 1);
        source.put("a", 2);

        TextChunk chunk = new TextChunk("正文", source);

        assertThat(chunk.metadata().keySet()).containsExactly("b", "a");
        assertThatThrownBy(() -> chunk.metadata().put("c", 3))
                .isInstanceOf(UnsupportedOperationException.class);
    }

    @Test
    void nestedValuesAreShallowlySharedNotCopied() {
        List<String> nested = new ArrayList<>(List.of("x"));
        TextChunk chunk = new TextChunk("正文", Map.of("k", nested));

        nested.add("y");

        // “浅不可变”是有意语义：嵌套对象仍可穿透修改
        assertThat(chunk.metadata().get("k")).isEqualTo(List.of("x", "y"));
    }

    @Test
    void nullMetadataBecomesEmpty() {
        TextChunk chunk = new TextChunk("正文", null);

        assertThat(chunk.metadata()).isEmpty();
        assertThatThrownBy(() -> chunk.metadata().put("c", 3))
                .isInstanceOf(UnsupportedOperationException.class);
    }

    @Test
    void nullTextIsRejected() {
        assertThatThrownBy(() -> new TextChunk(null, Map.of()))
                .isInstanceOf(NullPointerException.class)
                .hasMessageContaining("text 不能为 null");
        // 空白串与空串允许：空行组修正确保纯空行内容不被丢弃
        assertThat(new TextChunk("  ", Map.of()).text()).isEqualTo("  ");
        assertThat(new TextChunk("", Map.of()).text()).isEmpty();
    }
}
