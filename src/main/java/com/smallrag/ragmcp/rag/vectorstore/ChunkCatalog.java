package com.smallrag.ragmcp.rag.vectorstore;

import java.util.List;
import java.util.Optional;

/**
 * chunk 目录端口：供图查询与编辑工具枚举/定位 chunk。
 *
 * <p>除全量（或按文档）枚举外，图查询还按 point id、父块 id、标题路径做定向查找，
 * 避免为一次子图扩展构建全库图。
 *
 * @author zjk
 */
public interface ChunkCatalog {

    /**
     * 列出 chunk；docId 为 null 时全量枚举（按实现的自然顺序，
     * 调用方自行排序）。
     *
     * @param docId 可选文档 id
     * @return chunk 摘要列表
     * @throws IllegalStateException 读取失败时
     */
    List<ChunkSummary> listChunks(String docId) throws IllegalStateException;

    /**
     * 按 point id 精确查找单个 chunk。
     *
     * @param pointId chunk 点 id
     * @return 命中时的 chunk 摘要
     * @throws IllegalStateException 读取失败时
     */
    Optional<ChunkSummary> findByPointId(String pointId) throws IllegalStateException;

    /**
     * 按父块业务 id（metadata {@code parent_id}）查找 chunk。
     *
     * @param parentId 父块业务 id（如 {@code docId#p0}）
     * @return 匹配的 chunk 摘要列表（含父块自身，调用方按需过滤）
     * @throws IllegalStateException 读取失败时
     */
    List<ChunkSummary> findByParentId(String parentId) throws IllegalStateException;

    /**
     * 按标题路径查找 chunk；docId 为 null 时跨文档。
     *
     * @param docId       可选文档 id
     * @param headingPath 完整标题路径（如 {@code 指南 > 安装}）
     * @return 匹配的 chunk 摘要列表
     * @throws IllegalStateException 读取失败时
     */
    List<ChunkSummary> findByHeadingPath(String docId, String headingPath) throws IllegalStateException;
}
