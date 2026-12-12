package com.smallrag.ragmcp.rag.archive;

import com.smallrag.ragmcp.config.RagProperties;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.ObjectMapper;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * @author zjk
 */
class DocumentArchiveTest {

    @TempDir
    Path tempDir;

    @Test
    void savesListsMarksAndDeletesDocuments() {
        DocumentArchive archive = archive();
        String firstId = "11111111-1111-1111-1111-111111111111";
        String secondId = "22222222-2222-2222-2222-222222222222";

        archive.save(firstId, "第一段原文", Map.of("source", "handbook"), "signature-1");
        archive.save(secondId, "第二段原文", Map.of("source", "faq"), "signature-1");

        assertThat(archive.listAll()).hasSize(2);
        ArchivedDocument first = archive.listAll().stream()
                .filter(document -> document.documentId().equals(firstId))
                .findFirst()
                .orElseThrow();
        assertThat(first.text()).isEqualTo("第一段原文");
        assertThat(first.metadata()).containsEntry("source", "handbook");
        assertThat(first.chunkSignature()).isEqualTo("signature-1");

        archive.markIndexed(firstId, "signature-2");
        ArchivedDocument updated = archive.listAll().stream()
                .filter(document -> document.documentId().equals(firstId))
                .findFirst()
                .orElseThrow();
        assertThat(updated.chunkSignature()).isEqualTo("signature-2");

        archive.delete(firstId);
        assertThat(archive.listAll())
                .singleElement()
                .extracting(ArchivedDocument::documentId)
                .isEqualTo(secondId);
    }

    @Test
    void keepsNullSignatureForPendingDocuments() {
        DocumentArchive archive = archive();
        String documentId = "33333333-3333-3333-3333-333333333333";

        archive.save(documentId, "待建索引的原文", Map.of(), null);

        assertThat(archive.listAll())
                .singleElement()
                .extracting(ArchivedDocument::chunkSignature)
                .isNull();
    }

    @Test
    void findsArchivedDocumentById() {
        DocumentArchive archive = archive();
        String documentId = "44444444-4444-4444-4444-444444444444";
        archive.save(documentId, "可被查找的原文", Map.of("source", "faq"), "signature");

        assertThat(archive.find(documentId))
                .isPresent()
                .get()
                .extracting(ArchivedDocument::text)
                .isEqualTo("可被查找的原文");
        assertThat(archive.find("55555555-5555-5555-5555-555555555555")).isEmpty();
    }

    @Test
    void listSummariesUsesIndexAndSurvivesIndexLoss() throws Exception {
        Path documents = tempDir.resolve("documents");
        DocumentArchive archive = archive();
        String firstId = "66666666-6666-6666-6666-666666666666";
        String secondId = "77777777-7777-7777-7777-777777777777";
        archive.save(firstId, "第一段原文", Map.of("source", "handbook"), "signature-1");
        archive.save(secondId, "第二段原文", Map.of("source", "faq"), "signature-1");

        assertThat(archive.listSummaries()).hasSize(2);
        assertThat(archive.listSummaries()).allSatisfy(summary ->
                assertThat(summary.textLength()).isPositive());

        // 重新打开应直接读取摘要索引（而不是重建）
        DocumentArchive reopenedWithIndex = archive();
        assertThat(reopenedWithIndex.listSummaries()).hasSize(2);

        archive.markIndexed(firstId, "signature-2");
        assertThat(archive.listSummaries().stream()
                .anyMatch(summary -> summary.documentId().equals(firstId)))
                .as("守卫：firstId 摘要必须存在").isTrue();
        assertThat(archive.listSummaries()).anySatisfy(summary -> {
            if (summary.documentId().equals(firstId)) {
                assertThat(summary.chunkSignature()).isEqualTo("signature-2");
            }
        });

        // 删掉摘要索引后应能从原文文件重建
        java.nio.file.Files.deleteIfExists(documents.resolve(".archive").resolve("index.json"));
        DocumentArchive reopened = archive();
        assertThat(reopened.listSummaries())
                .extracting(ArchivedDocumentSummary::documentId)
                .containsExactlyInAnyOrder(firstId, secondId);
    }

    @Test
    void markMetadataPreservesUpdatedAtAndSignature() {
        DocumentArchive archive = archive();
        String documentId = "cccccccc-cccc-cccc-cccc-cccccccccccc";
        archive.save(documentId, "原文", Map.of("source", "handbook"), "signature-1");
        String updatedAt = archive.find(documentId).orElseThrow().updatedAt();

        assertThat(archive.markMetadata(documentId, "_retention_vectors_deleted_at",
                "2026-12-12T00:00:00Z")).isTrue();

        ArchivedDocument marked = archive.find(documentId).orElseThrow();
        assertThat(marked.updatedAt()).isEqualTo(updatedAt);
        assertThat(marked.chunkSignature()).isEqualTo("signature-1");
        assertThat(marked.text()).isEqualTo("原文");
        assertThat(marked.metadata())
                .containsEntry("_retention_vectors_deleted_at", "2026-12-12T00:00:00Z")
                .containsEntry("source", "handbook");
        assertThat(archive.listSummaries()).singleElement().satisfies(summary -> {
            assertThat(summary.updatedAt()).isEqualTo(updatedAt);
            assertThat(summary.metadata())
                    .containsEntry("_retention_vectors_deleted_at", "2026-12-12T00:00:00Z");
        });
    }

    @Test
    void markMetadataReturnsFalseWhenDocumentMissing() {
        DocumentArchive archive = archive();
        String documentId = "dddddddd-dddd-dddd-dddd-dddddddddddd";

        // 归档文件不存在：保留告警 no-op，但返回值让调用方可观察失败
        assertThat(archive.markMetadata(documentId, "_retention_vectors_deleted_at",
                "2026-12-12T00:00:00Z")).isFalse();
        assertThat(archive.find(documentId)).isEmpty();
    }

    @Test
    void rejectsNonUuidDocumentId() {
        assertThatThrownBy(() -> archive().save("../escape", "text", Map.of(), "signature"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("非法文档 id");
    }

    @Test
    void sameIdExternalFileChangeRebuildsStaleIndex() throws Exception {
        DocumentArchive archive = archive();
        String documentId = "88888888-8888-8888-8888-888888888888";
        archive.save(documentId, "原始文本内容", Map.of("source", "old"), "sig-1");
        archive.listSummaries();

        // 同 id 文件被外部替换（save 写文件成功、persistIndex 失败的窗口）：
        // id 集合不变但内容已变，摘要索引必须据指纹重建而非沿用旧摘要
        Path file = tempDir.resolve("documents").resolve(documentId + ".json");
        new ObjectMapper().writeValue(file.toFile(), new ArchivedDocument(
                documentId, "外部替换的新文本内容明显更长一些", Map.of("source", "new"), "sig-2",
                "2026-12-11T00:00:00Z"));

        DocumentArchive reopened = archive();

        assertThat(reopened.listSummaries()).singleElement().satisfies(summary -> {
            assertThat(summary.chunkSignature()).isEqualTo("sig-2");
            assertThat(summary.metadata()).containsEntry("source", "new");
        });
    }

    @Test
    @SuppressWarnings("unchecked")
    void persistedIndexCarriesFingerprints() throws Exception {
        DocumentArchive archive = archive();
        String firstId = "99999999-9999-9999-9999-999999999999";
        String secondId = "aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa";
        archive.save(firstId, "第一段原文", Map.of(), "signature-1");
        archive.save(secondId, "第二段原文", Map.of(), "signature-1");

        Path indexFile = tempDir.resolve("documents").resolve(".archive").resolve("index.json");
        Map<String, Object> index = new ObjectMapper()
                .readValue(java.nio.file.Files.readString(indexFile), Map.class);

        assertThat((Map<String, Object>) index.get("fingerprints"))
                .containsOnlyKeys(firstId, secondId);
    }

    @Test
    void runtimeUnwritableArchiveDegradesAfterFailure() throws Exception {
        DocumentArchive archive = archive();
        String documentId = "bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb";
        Path documents = tempDir.resolve("documents");
        archive.save(documentId, "第一篇原文", Map.of(), "signature-1");

        Set<PosixFilePermission> original = Files.getPosixFilePermissions(documents);
        try {
            Files.setPosixFilePermissions(documents, PosixFilePermissions.fromString("r-xr-xr-x"));
            Assumptions.assumeFalse(Files.isWritable(documents), "当前用户仍可写只读目录（如 root），跳过");

            assertThatThrownBy(() -> archive.save(documentId, "第二篇原文", Map.of(), "signature-2"))
                    .isInstanceOf(IllegalStateException.class);
            assertThat(archive.isEnabled()).isFalse();

            // 降级后静默跳过，不再反复失败；标志保留到进程重启
            assertThatCode(() -> archive.save(documentId, "第三篇原文", Map.of(), "signature-3"))
                    .doesNotThrowAnyException();
            assertThat(archive.listAll()).isEmpty();
        } finally {
            Files.setPosixFilePermissions(documents, original);
        }
    }

    private DocumentArchive archive() {
        RagProperties properties = new RagProperties();
        properties.setArchiveDir(tempDir.resolve("documents").toString());
        return new DocumentArchive(new ObjectMapper(), properties);
    }
}
