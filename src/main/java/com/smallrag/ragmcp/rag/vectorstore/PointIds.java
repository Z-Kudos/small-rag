package com.smallrag.ragmcp.rag.vectorstore;

import java.nio.charset.StandardCharsets;
import java.util.Optional;
import java.util.UUID;

/**
 * point id 的确定性映射：同一文档在相同切分配置下重复写入会覆盖同一批 point，
 * 不再依赖“先写后删旧”。
 *
 * <p>拼接约定：{@code chunkPointUuid} 的 documentId 可以包含 {@code ':'}（目录导入的
 * {@code label::相对路径}），但切分签名是定长十六进制、块序号是十进制整数，因此从右侧
 * 解析不存在歧义；签名格式变化时必须重新评估该不变量。
 *
 * @author zjk
 */
public final class PointIds {

    private PointIds() {
    }

    /**
     * 严格解析客户端传入的 point id：必须是 UUID 字符串（大小写不敏感）。
     *
     * <p>JDK 的 {@link UUID#fromString} 是宽松解析（{@code "1-1-1-1-1"} 也会成功），
     * 直接把结果发给 Qdrant 可能命中与字面量无关的 point，而 SQLite 按字面量查询则不会命中；
     * 因此拒绝非 UUID 与省略字段的宽松形式。
     *
     * <p>大小写不是错误：大写是同一 UUID 的另一种拼写，返回的 {@link UUID} 由调用方
     * 以 {@code toString()} 规范化为小写后再访问后端。
     *
     * @param value point id 字符串
     * @return 解析后的 UUID
     * @throws IllegalArgumentException 为 null、不是 UUID 或不是 UUID 的完整形式时
     */
    static UUID parsePointId(String value) {
        if (value == null) {
            throw new IllegalArgumentException("point id 不能为 null");
        }
        UUID uuid;
        try {
            uuid = UUID.fromString(value);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("非法的 point id（必须是 UUID）: " + value, e);
        }
        if (!uuid.toString().equalsIgnoreCase(value)) {
            throw new IllegalArgumentException("非法的 point id（必须是规范 UUID）: " + value);
        }
        return uuid;
    }

    /**
     * 严格解析的可选形式：非法值返回 empty 而不是抛异常（只读查询用）。
     *
     * @param value point id 字符串
     * @return 规范 UUID，或 empty
     */
    static Optional<UUID> tryParsePointId(String value) {
        try {
            return Optional.of(parsePointId(value));
        } catch (IllegalArgumentException e) {
            return Optional.empty();
        }
    }

    /**
     * parent_id → 父块 point id 的确定性映射，重切后保持稳定。
     *
     * @param parentId 父块业务 id
     * @return 稳定的 point UUID
     */
    public static UUID parentPointUuid(String parentId) {
        return UUID.nameUUIDFromBytes(("parent:" + parentId).getBytes(StandardCharsets.UTF_8));
    }

    /**
     * 子块 point id：由文档 id、切分配置签名与块序号确定性生成。
     *
     * <p>同一文档在相同切分配置下重复写入会覆盖同一批 point，不再依赖“先写后删旧”；
     * 切分配置变化时签名变化，新旧 id 不同，仍由 {@code reindex} 写入后删除旧片段。
     *
     * @param documentId 文档 id
     * @param signature  切分配置签名
     * @param index      块序号
     * @return 稳定的 point UUID
     */
    public static UUID chunkPointUuid(String documentId, String signature, int index) {
        return UUID.nameUUIDFromBytes(("chunk:" + documentId + ":" + signature + ":" + index)
                .getBytes(StandardCharsets.UTF_8));
    }
}
