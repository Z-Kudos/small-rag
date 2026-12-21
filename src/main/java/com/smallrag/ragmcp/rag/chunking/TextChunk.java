package com.smallrag.ragmcp.rag.chunking;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

/**
 * 切分后的文本片段及其附加元数据。
 *
 * <p>不可变性是<b>浅</b>的：metadata 顶层 Map 在构造时复制并冻结（保持插入顺序），
 * 但嵌套值（如 List）不做防御性拷贝，调用方修改嵌套对象仍会穿透到本 record。
 *
 * @param text     片段正文，不能为 null（空白串允许）
 * @param metadata 切分器附加的元数据（如 parent_id、heading_path），可为空
 *
 * @author zjk
 */
public record TextChunk(String text, Map<String, Object> metadata) {

    public TextChunk {
        text = Objects.requireNonNull(text, "text 不能为 null");
        metadata = metadata == null ? Map.of() : Collections.unmodifiableMap(new LinkedHashMap<>(metadata));
    }
}
