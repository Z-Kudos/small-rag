package com.smallrag.ragmcp.mcp;

import com.smallrag.ragmcp.rag.vectorstore.ChunkCatalog;
import com.smallrag.ragmcp.rag.vectorstore.ChunkSummary;
import com.smallrag.ragmcp.rag.vectorstore.PointIds;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.mockito.Mockito.when;

/**
 * mcp 工具测试共享的 chunk 目录夹具：一份含父块、两个子块与另一篇文档的样本数据，
 * 以及与之匹配的 {@link ChunkCatalog} 桩（避免多个测试类各自复制同一份夹具而漂移）。
 *
 * @author zjk
 */
final class ChunkCatalogFixture {

    static final String PARENT_ID = "doc-1#p0";
    static final String PARENT_POINT = PointIds.parentPointUuid(PARENT_ID).toString();
    static final String CHILD_1_POINT = childPoint("child-1");
    static final String CHILD_2_POINT = childPoint("child-2");
    static final String DOC_2_POINT =
            UUID.nameUUIDFromBytes("doc-2".getBytes(StandardCharsets.UTF_8)).toString();

    private ChunkCatalogFixture() {
    }

    /** 按查询方法桩好样本数据的目录。 */
    static ChunkCatalog stub(ChunkCatalog catalog) {
        when(catalog.listChunks(null)).thenReturn(sampleChunks());
        when(catalog.listChunks("doc-1")).thenReturn(sampleChunks().stream()
                .filter(chunk -> "doc-1".equals(chunk.metadata().get("doc_id"))).toList());
        when(catalog.findByPointId(PARENT_POINT)).thenReturn(sampleChunks().stream()
                .filter(chunk -> PARENT_POINT.equals(chunk.pointId())).findFirst());
        when(catalog.findByParentId(PARENT_ID)).thenReturn(sampleChunks().stream()
                .filter(chunk -> PARENT_ID.equals(chunk.metadata().get("parent_id"))).toList());
        when(catalog.findByHeadingPath("doc-1", "指南 > 安装")).thenReturn(sampleChunks().stream()
                .filter(chunk -> "doc-1".equals(chunk.metadata().get("doc_id"))
                        && "指南 > 安装".equals(chunk.metadata().get("heading_path"))).toList());
        return catalog;
    }

    static List<ChunkSummary> sampleChunks() {
        return List.of(
                new ChunkSummary(PARENT_POINT, "父块正文内容在此", Map.of(
                        "doc_id", "doc-1",
                        "chunk_type", "parent",
                        "parent_id", PARENT_ID,
                        "parent_index", 0,
                        "heading_path", "指南 > 安装",
                        "source_path", "/data/sources/docs/a.md",
                        "links", List.of("b.md"))),
                new ChunkSummary(CHILD_1_POINT, "子块一内容", Map.of(
                        "doc_id", "doc-1",
                        "chunk_type", "child",
                        "parent_id", PARENT_ID,
                        "parent_index", 0,
                        "chunk_index", 0,
                        "heading_path", "指南 > 安装",
                        "source_path", "/data/sources/docs/a.md")),
                new ChunkSummary(CHILD_2_POINT, "子块二内容", Map.of(
                        "doc_id", "doc-1",
                        "chunk_type", "child",
                        "parent_id", PARENT_ID,
                        "parent_index", 0,
                        "chunk_index", 1,
                        "heading_path", "指南 > 安装",
                        "source_path", "/data/sources/docs/a.md")),
                // 固定 id：每次 sampleChunks() 都生成新 UUID 会让多个 stub 之间互相不一致
                new ChunkSummary(DOC_2_POINT, "另一篇文档的内容", Map.of(
                        "doc_id", "doc-2",
                        "chunk_type", "chunk",
                        "chunk_index", 0,
                        "source_path", "/data/sources/docs/b.md")));
    }

    private static String childPoint(String suffix) {
        return UUID.nameUUIDFromBytes(("child:" + PARENT_POINT + ":" + suffix)
                .getBytes(StandardCharsets.UTF_8)).toString();
    }
}
