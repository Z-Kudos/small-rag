package com.smallrag.ragmcp.rag.vectorstore;

import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * 文档 point 的底层存储端口：屏蔽 Qdrant / SQLite 等后端
 * 在“枚举旧 point、按 id 删除、取回父块、清理孤儿片段”上的差异。
 *
 * <p>向量读写（upsert / similaritySearch）继续走 Spring AI 的
 * {@code VectorStore}；本接口只承载 {@code VectorStore} 表达不了的操作。
 *
 * <p>契约（新后端实现必须遵守）：
 * <table border="1">
 *   <caption>方法与失败语义</caption>
 *   <tr><th>方法</th><th>入参</th><th>失败语义</th></tr>
 *   <tr><td>{@link #findPointIds}</td><td>null / 空白 docId 返回空集（不查库，所有后端一致）</td>
 *       <td>读取失败返回 {@code Optional.empty()}，由调用方回退到先删后写</td></tr>
 *   <tr><td>{@link #deletePoints}</td><td>null / 空集合为空操作；元素必须是 UUID 字符串
 *       （大小写不敏感，后端按小写规范形式访问），非法元素抛
 *       {@link IllegalArgumentException}（访问后端之前）</td>
 *       <td>失败抛 {@link IllegalStateException}，由调用方显式处理。
 *       <b>原子性因后端而异</b>：SQLite 把多批删除包在单事务里（失败整体回滚）；
 *       Qdrant 逐批删除（尽力而为，失败时前面的批次可能已生效）。调用方必须按
 *       “失败后状态未知”做幂等重试，不能假定零副作用</td></tr>
 *   <tr><td>{@link #cleanupOrphans}</td><td>无入参</td>
 *       <td>任一步失败抛 {@link IllegalStateException}；同样可能已删除部分片段
 *       （Qdrant 先删 legacy 片段再扫描父块），返回值只在成功时可信</td></tr>
 *   <tr><td>{@link #fetchParents}</td><td>null / 空集合返回空 map；元素是父块业务 id</td>
 *       <td>整体取回失败返回空 map（调用方回退为子块结果）</td></tr>
 * </table>
 *
 * <p>父块 point id 的推导规则是端口契约的一部分：{@code PointIds.parentPointUuid(parentId)}
 * 的 UUID 字符串。两种失败信号并存是有意的：维护型写入（删除 / 清理）必须显式失败，
 * 检索增强（取回父块 / 枚举旧 id）允许降级并回退。
 *
 * @author zjk
 */
public interface DocumentPointsPort {

    /**
     * 查询文档现有 point id；失败时返回 empty，由调用方回退到先删后写。
     *
     * @param docId 文档 id；null 或空白时返回空集
     * @return point id 集合；读取失败时为 {@code Optional.empty()}
     */
    Optional<Set<String>> findPointIds(String docId);

    /**
     * 按 point id 删除。
     *
     * @param pointIds point id 集合（UUID 字符串）；null 或空集合为空操作
     * @throws IllegalStateException 删除失败时
     */
    void deletePoints(Set<String> pointIds) throws IllegalStateException;

    /**
     * 清理全量重建后的孤儿片段：无对应子块的父块，以及缺少
     * {@code chunk_type} 的旧版本片段。
     *
     * @return 扫描与删除统计
     * @throws IllegalStateException 任一步失败时
     */
    CleanupResult cleanupOrphans() throws IllegalStateException;

    /**
     * 按父块业务 id 批量取回父块正文与可选向量。
     *
     * <p>实现的 point id 必须由 {@code PointIds.parentPointUuid(parentId)} 推导。
     *
     * @param parentIds 父块业务 id 集合；null 或空集合返回空 map
     * @return 以 parent_id 为 key 的结果；整体取回失败时返回空 map（调用方回退为子块结果）
     */
    Map<String, ParentPoint> fetchParents(Set<String> parentIds);
}
