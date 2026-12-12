package com.smallrag.ragmcp.rag.vectorstore;

import java.util.List;
import java.util.Optional;

/**
 * chunk 目录端口：供图查询与编辑工具枚举/定位 chunk。
 *
 * <p>除全量（或按文档）枚举外，图查询还按 point id、父块 id、标题路径做定向查找，
 * 避免为一次子图扩展构建全库图。
 *
 * <p>契约：docId / pointId / parentId / headingPath 为 null 或空白时按“未过滤”
 * 或“无结果”处理（具体见各方法）；无效 id（如非 UUID 的 pointId）返回空结果，
 * 不抛异常。point id 在真实后端恒为 UUID 字符串。
 *
 * <p><b>内存语义</b>：枚举方法返回全量物化列表，每条都含正文与 metadata；
 * 对 5 万片段级的知识库构建全库图时，全部正文会同时驻留堆。
 * 调用方应只在需要正文时使用，路径索引等只需 metadata 的场景仍无法避免全量读取
 * （端口暂无仅 metadata 的投影）。
 *
 * @author zjk
 */
public interface ChunkCatalog {

    /**
     * 列出 chunk；docId 为 null 或空白时全量枚举（按实现的自然顺序，
     * 调用方自行排序）。
     *
     * @param docId 可选文档 id
     * @return chunk 摘要列表（全量物化，含正文）
     * @throws IllegalStateException 读取失败时
     */
    List<ChunkSummary> listChunks(String docId) throws IllegalStateException;

    /**
     * 按 point id 精确查找单个 chunk。
     *
     * @param pointId chunk 点 id（UUID 字符串）；null、空白或非 UUID 时返回空
     * @return 命中时的 chunk 摘要
     * @throws IllegalStateException 读取失败时
     */
    Optional<ChunkSummary> findByPointId(String pointId) throws IllegalStateException;

    /**
     * 按父块业务 id（metadata {@code parent_id}）查找 chunk。
     *
     * @param parentId 父块业务 id（如 {@code docId#p0}）；null 或空白时返回空列表
     * @return 匹配的 chunk 摘要列表（含父块自身，调用方按需过滤）
     * @throws IllegalStateException 读取失败时
     */
    List<ChunkSummary> findByParentId(String parentId) throws IllegalStateException;

    /**
     * 按标题路径查找 chunk；docId 为 null 或空白时跨文档。
     *
     * @param docId       可选文档 id
     * @param headingPath 完整标题路径（如 {@code 指南 > 安装}）；null 或空白时返回空列表
     * @return 匹配的 chunk 摘要列表
     * @throws IllegalStateException 读取失败时
     */
    List<ChunkSummary> findByHeadingPath(String docId, String headingPath) throws IllegalStateException;
}
