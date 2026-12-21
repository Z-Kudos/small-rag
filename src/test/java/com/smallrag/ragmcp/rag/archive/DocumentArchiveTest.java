package com.smallrag.ragmcp.rag.archive;

import com.smallrag.ragmcp.config.RagProperties;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.ObjectMapper;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.List;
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
    void findNonUuidDocumentIdReturnsEmpty() {
        DocumentArchive archive = archive();

        // find 的 Optional 语义也覆盖非法 id：调用方统一按“不存在”处理，写操作仍严格校验
        assertThat(archive.find("../escape")).isEmpty();
        assertThat(archive.find("not-a-uuid")).isEmpty();
    }

    @Test
    void listSummariesUsesIndexAndSurvivesIndexLoss() throws Exception {
        Path documents = tempDir.resolve("documents");
        DocumentArchive archive = archive();
        String firstId = "66666666-6666-6666-6666-666666666666";
        String secondId = "77777777-7777-7777-7777-777777777777";
        archive.save(firstId, "第一段原文", Map.of("source", "handbook"), "signature-1");
        archive.save(secondId, "第二段原文", Map.of("source", "faq"), "signature-1");
        // 索引写入批量延迟：显式落盘后再重新打开，确保验证的是读索引路径
        archive.flush();

        assertThat(archive.listSummaries()).hasSize(2);
        assertThat(archive.listSummaries()).allSatisfy(summary ->
                assertThat(summary.textLength()).isPositive());

        // 重新打开应直接读取摘要索引（而不是重建）
        DocumentArchive reopenedWithIndex = archive();
        assertThat(reopenedWithIndex.listSummaries()).hasSize(2);

        archive.markIndexed(firstId, "signature-2");
        // 先锁定目标条目再断言：anySatisfy 会被任意一个不含 firstId 的摘要无条件满足
        assertThat(archive.listSummaries())
                .filteredOn(summary -> summary.documentId().equals(firstId))
                .singleElement()
                .satisfies(summary -> assertThat(summary.chunkSignature()).isEqualTo("signature-2"));

        // 删掉摘要索引后应能从原文文件重建
        java.nio.file.Files.deleteIfExists(documents.resolve(".archive").resolve("index.json"));
        DocumentArchive reopened = archive();
        assertThat(reopened.listSummaries())
                .extracting(ArchivedDocumentSummary::documentId)
                .containsExactlyInAnyOrder(firstId, secondId);
    }

    @Test
    @SuppressWarnings("unchecked")
    void listSummariesReadsPersistedIndexInsteadOfRebuilding() throws Exception {
        DocumentArchive archive = archive();
        String documentId = "88888888-8888-8888-8888-888888888888";
        archive.save(documentId, "原文", Map.of(), "signature-original");
        archive.flush();

        // 在索引里写入可识别哨兵（指纹不变）：读索引会看到哨兵，重建则回到 signature-original
        Path indexFile = tempDir.resolve("documents").resolve(".archive").resolve("index.json");
        ObjectMapper mapper = new ObjectMapper();
        Map<String, Object> index = mapper.readValue(Files.readString(indexFile), Map.class);
        Map<String, Object> documents = (Map<String, Object>) index.get("documents");
        Map<String, Object> summary = (Map<String, Object>) documents.get(documentId);
        summary.put("chunkSignature", "sentinel-from-index");
        Files.writeString(indexFile, mapper.writeValueAsString(index));

        DocumentArchive reopened = archive();
        assertThat(reopened.listSummaries())
                .singleElement()
                .extracting(ArchivedDocumentSummary::chunkSignature)
                .isEqualTo("sentinel-from-index");
    }

    @Test
    void verifyAllReadableReportsCorruptFileSkippedByIndexRebuild() throws Exception {
        DocumentArchive archive = archive();
        String readableId = "eeeeeeee-eeee-eeee-eeee-eeeeeeeeeeee";
        String corruptId = "ffffffff-ffff-ffff-ffff-ffffffffffff";
        archive.save(readableId, "可读的归档原文", Map.of(), "sig");
        archive.save(corruptId, "损坏前的归档原文", Map.of(), "sig");
        archive.flush();
        Files.writeString(tempDir.resolve("documents").resolve(corruptId + ".json"), "{corrupt");

        // 指纹变化触发索引重建：损坏文件被 ensureIndex 静默跳过，摘要里看不到它
        DocumentArchive reopened = archive();
        assertThat(reopened.listSummaries())
                .extracting(ArchivedDocumentSummary::documentId)
                .containsExactly(readableId);
        assertThat(reopened.verifyAllReadable()).containsExactly(corruptId);
    }

    @Test
    void verifyAllReadablePassesForIntactArchive() {
        DocumentArchive archive = archive();
        archive.save("abababab-abab-abab-abab-abababababab", "完整的归档原文", Map.of(), "sig");

        assertThat(archive.verifyAllReadable()).isEmpty();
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

        // 归档文件不存在：保留告警，但返回值让调用方可观察失败
        assertThat(archive.markMetadata(documentId, "_retention_vectors_deleted_at",
                "2026-12-12T00:00:00Z")).isFalse();
        assertThat(archive.find(documentId)).isEmpty();
    }

    @Test
    void markMetadataRemovesMissingFileFromPersistedSummaryIndex() throws Exception {
        DocumentArchive archive = archive();
        String documentId = "dededede-dede-4ede-8ede-dededededede";
        archive.save(documentId, "原文", Map.of(), "sig-1");
        archive.flush();
        Files.deleteIfExists(tempDir.resolve("documents").resolve(documentId + ".json"));

        assertThat(archive.markMetadata(documentId, "_retention_vectors_deleted_at",
                "2026-12-12T00:00:00Z")).isFalse();

        // 陈旧摘要必须移除并落盘：否则 TTL 每轮都会对同一个已消失的文档重复计数
        assertThat(archive.listSummaries()).isEmpty();
        assertThat(archive().listSummaries()).isEmpty();
    }

    @Test
    void invalidateAllSignaturesClearsEverySignatureAndPersistsIndexOnce() {
        CountingArchive archive = countingArchive();
        String firstId = "12121212-1212-4212-8212-121212121212";
        String secondId = "34343434-3434-4434-8434-343434343434";
        archive.save(firstId, "第一段原文", Map.of("source", "handbook"), "signature-1");
        archive.save(secondId, "第二段原文", Map.of("source", "faq"), "signature-1");
        int writesBefore = archive.indexWriteCount();

        assertThat(archive.invalidateAllSignatures()).isEqualTo(2);

        // 只失效签名：原文与元数据原样保留
        assertThat(archive.listAll()).allSatisfy(document -> {
            assertThat(document.chunkSignature()).isNull();
            assertThat(document.text()).isNotBlank();
            assertThat(document.metadata()).isNotEmpty();
        });
        // 批量读-改-写之后显式落盘一次
        assertThat(archive.indexWriteCount()).isEqualTo(writesBefore + 1);
        // 索引已落盘：重新打开直接读到失效签名，启动自愈才会重切
        assertThat(archive().listSummaries())
                .hasSize(2)
                .allSatisfy(summary -> assertThat(summary.chunkSignature()).isNull());
    }

    @Test
    void invalidateAllSignaturesFailsClosedWhenDocumentCannotBeRead() throws Exception {
        DocumentArchive archive = archive();
        String readableId = "12121212-1212-4212-8212-121212121212";
        String corruptId = "34343434-3434-4434-8434-343434343434";
        archive.save(readableId, "第一段原文", Map.of(), "signature-1");
        archive.save(corruptId, "第二段原文", Map.of(), "signature-1");
        Files.writeString(tempDir.resolve("documents").resolve(corruptId + ".json"), "{corrupt");

        // 任一篇失效失败都必须上抛（fail-closed）：调用方要在不可逆清空向量库之前中止
        assertThatThrownBy(archive::invalidateAllSignatures)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining(corruptId);
    }

    @Test
    void invalidateAllSignaturesFailsClosedWhenDocumentFileMissing() throws Exception {
        DocumentArchive archive = archive();
        String documentId = "89898989-8989-4898-8989-898989898989";
        archive.save(documentId, "原文", Map.of(), "signature-1");
        archive.flush();
        // 摘要里仍有此篇，但文件已消失：与 markMetadata 缺失用例同一外部删除场景
        Files.deleteIfExists(tempDir.resolve("documents").resolve(documentId + ".json"));

        // 文件缺失同样 fail-closed：不能静默少失效一篇后让调用方清空向量库
        assertThatThrownBy(archive::invalidateAllSignatures)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining(documentId);
    }

    @Test
    void invalidateAllSignaturesFailsWhenArchiveDisabled() throws Exception {
        Path notADirectory = tempDir.resolve("not-a-directory");
        Files.writeString(notADirectory, "x");
        RagProperties properties = new RagProperties();
        properties.setArchiveDir(notADirectory.toString());
        DocumentArchive archive = new DocumentArchive(new ObjectMapper(), properties);
        assertThat(archive.isEnabled()).isFalse();

        // 归档不可用时不能返回“0 篇已失效”假装成功
        assertThatThrownBy(archive::invalidateAllSignatures)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("不可用");
    }

    @Test
    void invalidateAllSignaturesFailsClosedWhenArchiveBecomesUnwritable() throws Exception {
        DocumentArchive archive = archive();
        String documentId = "56565656-5656-4656-8656-565656565656";
        archive.save(documentId, "待失效签名的原文", Map.of(), "signature-1");
        Path documents = tempDir.resolve("documents");
        Set<PosixFilePermission> original = Files.getPosixFilePermissions(documents);
        try {
            Files.setPosixFilePermissions(documents, PosixFilePermissions.fromString("r-xr-xr-x"));
            Assumptions.assumeFalse(Files.isWritable(documents), "当前用户仍可写只读目录（如 root），跳过");

            // 写失败会降级归档：必须上抛而不是部分失效后静默返回
            assertThatThrownBy(archive::invalidateAllSignatures)
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining(documentId);
            assertThat(archive.isEnabled()).isFalse();
        } finally {
            Files.setPosixFilePermissions(documents, original);
        }
    }

    @Test
    void rejectsNonUuidDocumentId() {
        assertThatThrownBy(() -> archive().save("../escape", "text", Map.of(), "signature"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("非法文档 id");
    }

    @Test
    void rejectsNonCanonicalUuidDocumentId() {
        // F-5-3：UUID.fromString 宽松接受的拼写与 DocumentReindexer/PointIds 的规范口径
        // 不一致（同 UUID 不同拼写会落到不同归档文件）；归档只接受规范小写形式
        assertThatThrownBy(() -> archive().save("1-1-1-1-1", "text", Map.of(), "signature"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("非法文档 id");
        assertThatThrownBy(() -> archive().save(
                "AAAAAAAA-AAAA-4AAA-8AAA-AAAAAAAAAAAA", "text", Map.of(), "signature"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("非法文档 id");
        // find 沿用同一严格判定：非规范拼写一律视为不存在（不读已规范保存的文件）
        DocumentArchive archive = archive();
        String documentId = "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb";
        archive.save(documentId, "原文", Map.of(), "sig");
        assertThat(archive.find("BBBBBBBB-BBBB-4BBB-8BBB-BBBBBBBBBBBB")).isEmpty();
    }

    @Test
    void markIndexedRemovesMissingFileFromSummaryIndex() throws Exception {
        // F-5-5：与 markMetadata 对齐——文件已消失时陈旧摘要必须移除并落盘，
        // 否则 listSummaries/TTL 预检会一直看到已消失的文档
        DocumentArchive archive = archive();
        String documentId = "dededede-dede-4ede-8ede-dededededede";
        archive.save(documentId, "原文", Map.of(), "sig-1");
        archive.flush();
        Files.deleteIfExists(tempDir.resolve("documents").resolve(documentId + ".json"));

        archive.markIndexed(documentId, "sig-2");

        assertThat(archive.listSummaries()).isEmpty();
        assertThat(archive().listSummaries()).isEmpty();
    }

    @Test
    void invalidateAllSignaturesCoversFilesMissingFromSummaryIndex() throws Exception {
        // F-5-4：摘要索引漏掉的真实文件（重建时被跳过的损坏文件）也必须被失效，
        // 否则全量重建清向量后启动自愈会因旧签名跳过它、向量永久缺失
        DocumentArchive archive = archive();
        String readableId = "12121212-1212-4212-8212-121212121212";
        String corruptId = "34343434-3434-4434-8434-343434343434";
        archive.save(readableId, "第一段原文", Map.of(), "signature-1");
        archive.save(corruptId, "第二段原文", Map.of(), "signature-1");
        archive.flush();
        Files.writeString(tempDir.resolve("documents").resolve(corruptId + ".json"), "{corrupt");

        // 重新打开：指纹变化触发索引重建，损坏文件被静默跳过、摘要里看不到它
        DocumentArchive reopened = archive();
        assertThat(reopened.listSummaries())
                .extracting(ArchivedDocumentSummary::documentId)
                .containsExactly(readableId);

        // fail-closed：并集遍历发现该文件不可失效即上抛，调用方必须在清空前中止
        assertThatThrownBy(reopened::invalidateAllSignatures)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining(corruptId);
    }

    @Test
    void resetSignatureQuietlyNullsSignatureOnly() throws Exception {
        // F-3-7：两处调用方共用的归档层实现——只复位签名，原文/元数据保留；null 入参为空操作
        DocumentArchive archive = archive();
        String documentId = "cccccccc-cccc-4ccc-8ccc-cccccccccccc";
        archive.save(documentId, "原文", Map.of("source", "handbook"), "signature-1");

        archive.resetSignatureQuietly(archive.find(documentId).orElseThrow());
        archive.resetSignatureQuietly(null);

        ArchivedDocument reset = archive.find(documentId).orElseThrow();
        assertThat(reset.chunkSignature()).isNull();
        assertThat(reset.text()).isEqualTo("原文");
        assertThat(reset.metadata()).containsEntry("source", "handbook");

        // 复位失败只告警不外抛：save 因原文为空必然被拒时，调用方原始异常不得被覆盖
        ArchivedDocument blank = new ArchivedDocument(documentId, " ", Map.of(), "signature-1", null);
        assertThatCode(() -> archive.resetSignatureQuietly(blank)).doesNotThrowAnyException();
    }

    @Test
    void saveRejectsBlankText() {
        // 空原文写进去后 readDocument 一律拒绝：摘要/列表都看不到，只会留下半文档
        assertThatThrownBy(() -> archive().save(
                "66666666-6666-4666-8666-666666666666", "   ", Map.of(), null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("原文不能为空");
    }

    @Test
    void markMetadataRejectsNullValue() {
        DocumentArchive archive = archive();
        String documentId = "77777777-7777-4777-8777-777777777777";
        archive.save(documentId, "原文", Map.of(), null);

        // 归档记录会丢弃 null 值：返回 true 是假回执（例如 TTL 防饿死标记）
        assertThatThrownBy(() -> archive.markMetadata(documentId, "key", null))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void verifyAllReadableFailsWhenArchiveDisabled() throws Exception {
        Path notADirectory = tempDir.resolve("not-a-directory");
        Files.writeString(notADirectory, "x");
        RagProperties properties = new RagProperties();
        properties.setArchiveDir(notADirectory.toString());
        DocumentArchive archive = new DocumentArchive(new ObjectMapper(), properties);
        assertThat(archive.isEnabled()).isFalse();

        // 空列表契约是“全部可读”：禁用时必须显式失败，不能给不可逆操作虚假安全感
        assertThatThrownBy(archive::verifyAllReadable)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("不可用");
    }

    @Test
    void verifyAllReadableReloadsIndexAfterExternalChange() throws Exception {
        DocumentArchive archive = archive();
        String documentId = "78787878-7878-4878-8878-787878787878";
        archive.save(documentId, "原始文本", Map.of(), "sig-1");
        assertThat(archive.verifyAllReadable()).isEmpty();

        // 外部替换为不可读内容：已加载的索引快照不能掩盖它
        Path file = tempDir.resolve("documents").resolve(documentId + ".json");
        Files.writeString(file, "{corrupt");

        assertThat(archive.verifyAllReadable()).containsExactly(documentId);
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
        archive.flush();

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

    @Test
    void unreadableArchiveDirectoryFailsWithoutWipingPersistedIndex() throws Exception {
        DocumentArchive archive = archive();
        String documentId = "a0a0a0a0-a0a0-4a0a-8a0a-a0a0a0a0a0a0";
        archive.save(documentId, "不可丢的归档原文", Map.of(), "sig-1");
        archive.flush();
        Path documents = tempDir.resolve("documents");
        Path indexFile = documents.resolve(".archive").resolve("index.json");
        String persistedBefore = Files.readString(indexFile);

        // 新实例：摘要索引尚未加载
        DocumentArchive reopened = archive();
        Set<PosixFilePermission> original = Files.getPosixFilePermissions(documents);
        try {
            Files.setPosixFilePermissions(documents, PosixFilePermissions.fromString("--x------"));
            Assumptions.assumeFalse(canList(documents), "当前用户仍可列目录（如 root），跳过");

            // 目录枚举失败必须显式报错，而不是当作空目录
            assertThatThrownBy(reopened::listSummaries)
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining(documents.toString());
            // 失败不得清空内存摘要并落盘：磁盘索引保持原样
            assertThat(Files.readString(indexFile)).isEqualTo(persistedBefore);
        } finally {
            Files.setPosixFilePermissions(documents, original);
        }

        // loaded 未被置位：权限恢复后同一实例重试成功
        assertThat(reopened.listSummaries())
                .singleElement()
                .extracting(ArchivedDocumentSummary::documentId)
                .isEqualTo(documentId);
    }

    private static boolean canList(Path directory) {
        try (var paths = Files.list(directory)) {
            paths.count();
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    @Test
    void unreadableDocumentFileFailsIndexLoadWithoutRewritingIndex() throws Exception {
        DocumentArchive archive = archive();
        String documentId = "a1a1a1a1-a1a1-4a1a-8a1a-a1a1a1a1a1a1";
        archive.save(documentId, "不可丢的归档原文", Map.of(), "sig-1");
        archive.flush();
        Path documents = tempDir.resolve("documents");
        Path file = documents.resolve(documentId + ".json");
        Path indexFile = documents.resolve(".archive").resolve("index.json");
        String persistedBefore = Files.readString(indexFile);

        // 新实例：摘要索引尚未加载；指纹变化迫使它从原文重建
        DocumentArchive reopened = archive();
        Set<PosixFilePermission> original = Files.getPosixFilePermissions(file);
        try {
            Files.setLastModifiedTime(file, FileTime.fromMillis(
                    Files.getLastModifiedTime(file).toMillis() + 2_000));
            Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("---------"));
            Assumptions.assumeFalse(Files.isReadable(file), "当前用户仍可读（如 root），跳过");

            // 权限 / 磁盘等瞬时 IO 失败必须显式报错，让 loaded 保持未置位以便重试；
            // 不能像损坏 JSON 那样静默跳过并把文件从索引里丢掉
            assertThatThrownBy(reopened::listSummaries)
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining(file.toString());
            // 失败不得把索引改写为空：磁盘索引保持原样
            assertThat(Files.readString(indexFile)).isEqualTo(persistedBefore);
        } finally {
            Files.setPosixFilePermissions(file, original);
        }

        // loaded 未被置位：权限恢复后同一实例重试成功
        assertThat(reopened.listSummaries())
                .singleElement()
                .extracting(ArchivedDocumentSummary::documentId)
                .isEqualTo(documentId);
    }

    @Test
    void failedDeleteKeepsDocumentReadableForSignatureRestore() throws Exception {
        DocumentArchive archive = archive();
        String documentId = "edededed-eded-eded-eded-edededededed";
        archive.save(documentId, "待恢复的原文", Map.of("source", "handbook"), "signature-1");
        Path documents = tempDir.resolve("documents");
        Set<PosixFilePermission> original = Files.getPosixFilePermissions(documents);
        try {
            Files.setPosixFilePermissions(documents, PosixFilePermissions.fromString("r-xr-xr-x"));
            Assumptions.assumeFalse(Files.isWritable(documents), "当前用户仍可写只读目录（如 root），跳过");

            assertThat(archive.delete(documentId)).isFalse();

            // 删除失败时文件仍在：调用方据此复位签名（null），而不是停留半删除态
            ArchivedDocument kept = archive.find(documentId).orElseThrow();
            assertThat(kept.text()).isEqualTo("待恢复的原文");
            assertThat(kept.chunkSignature()).isEqualTo("signature-1");
        } finally {
            Files.setPosixFilePermissions(documents, original);
        }

        archive.save(documentId, "待恢复的原文", Map.of("source", "handbook"), null);
        assertThat(archive.listSummaries())
                .singleElement()
                .extracting(ArchivedDocumentSummary::chunkSignature)
                .isNull();
    }

    @Test
    void batchesSummaryIndexWritesForBulkSave() throws Exception {
        CountingArchive archive = countingArchive();
        for (int i = 0; i < 50; i++) {
            archive.save(documentId(i), "第 " + i + " 篇原文", Map.of(), "signature-1");
        }

        // 摘要在内存中立即可见，不依赖索引落盘
        assertThat(archive.listSummaries()).hasSize(50);

        archive.flush();

        // 旧实现每篇写一次（50+）。新实现落盘间隔为 20：
        // 首次 ensureIndex 重建 1 次 + 第 20/40 次写各 1 次 + 显式 flush 1 次。
        assertThat(archive.indexWriteCount())
                .as("批量保存必须合并索引写入，而不是每篇全量重写")
                .isLessThanOrEqualTo(4);
        assertThat(indexDocuments()).hasSize(50);
    }

    @Test
    void writesIndexOnlyOnFlushBelowFlushInterval() {
        CountingArchive archive = countingArchive();
        for (int i = 0; i < 19; i++) {
            archive.save(documentId(i), "第 " + i + " 篇原文", Map.of(), "signature-1");
        }

        // 只有首次 ensureIndex 重建落盘的空索引
        assertThat(archive.indexWriteCount()).isEqualTo(1);

        archive.flush();

        assertThat(archive.indexWriteCount()).isEqualTo(2);

        // 无变更时 flush 不重复写
        archive.flush();

        assertThat(archive.indexWriteCount()).isEqualTo(2);
    }

    @Test
    void periodicFlushBoundsPendingIndexWrites() {
        CountingArchive archive = countingArchive();
        for (int i = 0; i < 20; i++) {
            archive.save(documentId(i), "第 " + i + " 篇原文", Map.of(), "signature-1");
        }

        // 首次重建 1 次 + 第 20 次写触发的周期落盘 1 次，无需显式 flush
        assertThat(archive.indexWriteCount()).isEqualTo(2);
    }

    @Test
    void reopenedArchiveAfterFlushReadsPersistedIndex() throws Exception {
        CountingArchive archive = countingArchive();
        for (int i = 0; i < 50; i++) {
            archive.save(documentId(i), "第 " + i + " 篇原文", Map.of(), "signature-1");
        }
        archive.flush();

        assertThat(indexDocuments()).hasSize(50);
        assertThat(archive().listSummaries()).hasSize(50);
    }

    @Test
    void reopenedArchiveWithoutFlushRebuildsFromDocumentFiles() {
        CountingArchive archive = countingArchive();
        for (int i = 0; i < 50; i++) {
            archive.save(documentId(i), "第 " + i + " 篇原文", Map.of(), "signature-1");
        }

        // 不 flush：模拟进程在落盘前崩溃。磁盘索引落后于原文文件，
        // ensureIndex 依据文件指纹判定陈旧并从原文重建，不丢摘要。
        assertThat(archive().listSummaries()).hasSize(50);
    }

    @Test
    void listsArchiveDirectoryOnlyOnceWhileIndexIsLoaded() {
        CountingArchive archive = countingArchive();
        archive.save(documentId(0), "原文", Map.of(), "signature-1");

        archive.listSummaries();
        archive.listSummaries();
        archive.listSummaries();

        // save 首次加载索引时枚举一次；索引已加载后 ensureIndex 必须短路，不再重列目录
        assertThat(archive.documentFileListings()).isEqualTo(1);
    }

    @Test
    void shutdownHookFlushesPendingIndex() {
        CountingArchive archive = countingArchive();
        archive.save(documentId(0), "原文", Map.of(), "signature-1");
        int writesBeforeShutdown = archive.indexWriteCount();

        archive.flushOnShutdown();

        assertThat(archive.indexWriteCount()).isEqualTo(writesBeforeShutdown + 1);
    }

    @Test
    void missingArchiveDirectoryFailsEnumerationInsteadOfLookingEmpty() throws Exception {
        DocumentArchive archive = archive();
        String documentId = "abababab-abab-abab-abab-abababababab";
        archive.save(documentId, "原文", Map.of(), "sig");
        Path documents = tempDir.resolve("documents");
        try (var paths = Files.walk(documents)) {
            for (Path path : paths.sorted(java.util.Comparator.reverseOrder()).toList()) {
                Files.delete(path);
            }
        }

        // 目录消失（卸载、误删）不能被当成“空归档”：空列表会让摘要索引清空并落盘
        assertThatThrownBy(archive::listAll)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("归档目录");
    }

    @Test
    void flushDoesNotRecreateDeletedArchiveDirectory() throws Exception {
        DocumentArchive archive = archive();
        String documentId = "56565656-5656-4656-8656-565656565656";
        archive.save(documentId, "原文", Map.of(), "sig-1");
        Path documents = tempDir.resolve("documents");
        try (var paths = Files.walk(documents)) {
            for (Path path : paths.sorted(java.util.Comparator.reverseOrder()).toList()) {
                Files.delete(path);
            }
        }

        // 脏索引 flush 试图落盘：归档目录已消失时只能告警失败，不能把目录复活
        archive.flush();

        assertThat(Files.exists(documents)).isFalse();
    }

    @Test
    void verifyAllReadableReportsAllIdsWhenArchiveDirectoryDeleted() throws Exception {
        DocumentArchive archive = archive();
        String firstId = "11111111-1111-1111-1111-111111111111";
        String secondId = "22222222-2222-2222-2222-222222222222";
        archive.save(firstId, "第一段原文", Map.of(), "sig-1");
        archive.save(secondId, "第二段原文", Map.of(), "sig-1");
        Path documents = tempDir.resolve("documents");
        try (var paths = Files.walk(documents)) {
            for (Path path : paths.sorted(java.util.Comparator.reverseOrder()).toList()) {
                Files.delete(path);
            }
        }

        // 目录消失但内存摘要非空：全部 id 必须报不可读（预检据此拒绝清空），
        // 且校验过程不得把目录复活
        assertThat(archive.verifyAllReadable()).containsExactly(firstId, secondId);
        assertThat(Files.exists(documents)).isFalse();
    }

    @Test
    void verifyAllReadableReportsAllIdsWhenArchiveDirectoryEmptyButSummariesExist() throws Exception {
        DocumentArchive archive = archive();
        String firstId = "33333333-3333-3333-3333-333333333333";
        String secondId = "44444444-4444-4444-4444-444444444444";
        archive.save(firstId, "第一段原文", Map.of(), "sig-1");
        archive.save(secondId, "第二段原文", Map.of(), "sig-1");
        archive.flush();
        Path documents = tempDir.resolve("documents");

        // 归档卷暂不可见（空挂载点）：目录还在但里面没有任何文件
        try (var paths = Files.walk(documents)) {
            for (Path path : paths.sorted(java.util.Comparator.reverseOrder()).toList()) {
                if (Files.isRegularFile(path)) {
                    Files.delete(path);
                }
            }
        }

        // 空目录不得被 reload 当成“全部已删除”：全部 id 报不可读且不落盘空索引
        assertThat(archive.verifyAllReadable()).containsExactly(firstId, secondId);
        assertThat(archive.listSummaries())
                .extracting(ArchivedDocumentSummary::documentId)
                .containsExactly(firstId, secondId);
        assertThat(documents.resolve(".archive").resolve("index.json")).doesNotExist();
    }

    @Test
    void verifyAllReadableReportsRetainedIdsWhenDirectoryDeletedWhileIndexUnloaded() throws Exception {
        DocumentArchive archive = archive();
        String firstId = "66666666-6666-4666-8666-666666666666";
        String secondId = "77777777-7777-4777-8777-777777777777";
        archive.save(firstId, "第一段原文", Map.of(), "sig-1");
        archive.save(secondId, "第二段原文", Map.of(), "sig-1");
        archive.flush();
        Path documents = tempDir.resolve("documents");

        // 构造 loaded=false 但保留摘要的状态（只能经公开 API 间接到达）：
        // 先让卷以空目录形态不可见，verifyAllReadable 内部 reload 后触发 0 文件守卫，
        // 保留摘要且不置 loaded——等价于 ArchiveSummaryIndexTest 中
        // reloadThenEnsureLoadedKeepsSummariesWhenVolumeIsInvisible 的索引级状态，
        // 此处经 DocumentArchive 公开入口复现，不直接操纵其私有 index 字段
        try (var paths = Files.walk(documents)) {
            for (Path path : paths.sorted(java.util.Comparator.reverseOrder()).toList()) {
                if (Files.isRegularFile(path)) {
                    Files.delete(path);
                }
            }
        }
        assertThat(archive.verifyAllReadable()).containsExactly(firstId, secondId);

        // 目录整体消失：必须直接返回保留快照的全部 id，而不是在 ensureIndex 的
        // 目录枚举处抛 IllegalStateException（快照须在 ensureIndex 之前取得）
        try (var paths = Files.walk(documents)) {
            for (Path path : paths.sorted(java.util.Comparator.reverseOrder()).toList()) {
                Files.delete(path);
            }
        }
        assertThat(archive.verifyAllReadable()).containsExactly(firstId, secondId);
        assertThat(Files.exists(documents)).isFalse();
    }

    @Test
    void freshEmptyArchiveStartsEmptyAndAcceptsSaves() {
        DocumentArchive archive = archive();

        assertThat(archive.listSummaries()).isEmpty();
        assertThat(archive.verifyAllReadable()).isEmpty();

        String documentId = "55555555-5555-4555-8555-555555555555";
        archive.save(documentId, "新鲜归档的原文", Map.of(), "sig-1");
        assertThat(archive.listSummaries())
                .singleElement()
                .extracting(ArchivedDocumentSummary::documentId)
                .isEqualTo(documentId);
        assertThat(archive.verifyAllReadable()).isEmpty();
    }

    @Test
    void markOperationsValidateIdBeforeLoadingIndex() {
        CountingArchive archive = countingArchive();

        assertThatThrownBy(() -> archive.markIndexed("not-a-uuid", "sig"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> archive.markMetadata("not-a-uuid", "key", "value"))
                .isInstanceOf(IllegalArgumentException.class);

        // 非法参数不得先触发昂贵的目录枚举/索引加载
        assertThat(archive.documentFileListings()).isZero();
    }

    private DocumentArchive archive() {
        RagProperties properties = new RagProperties();
        properties.setArchiveDir(tempDir.resolve("documents").toString());
        return new DocumentArchive(new ObjectMapper(), properties);
    }

    private CountingArchive countingArchive() {
        RagProperties properties = new RagProperties();
        properties.setArchiveDir(tempDir.resolve("documents").toString());
        return new CountingArchive(new ObjectMapper(), properties);
    }

    private static String documentId(int index) {
        return String.format("%08d-0000-4000-8000-000000000000", index);
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> indexDocuments() throws Exception {
        Path indexFile = tempDir.resolve("documents").resolve(".archive").resolve("index.json");
        Map<String, Object> index = new ObjectMapper()
                .readValue(Files.readString(indexFile), Map.class);
        return (Map<String, Object>) index.get("documents");
    }

    /**
     * 计数子类：把 {@code persistIndex} 作为测试接缝统计 index.json 实际写入次数。
     *
     * <p>不用文件 mtime / inode 计数：时间戳精度与文件系统实现会导致偶发误判；
     * 子类计数是确定性的，并且走的仍是真实落盘路径（调用 super）。
     */
    private static final class CountingArchive extends DocumentArchive {

        private int indexWrites;
        private int documentFileListings;

        private CountingArchive(ObjectMapper objectMapper, RagProperties properties) {
            super(objectMapper, properties);
        }

        @Override
        boolean persistIndex() {
            indexWrites++;
            return super.persistIndex();
        }

        @Override
        List<Path> documentFiles() {
            documentFileListings++;
            return super.documentFiles();
        }

        int indexWriteCount() {
            return indexWrites;
        }

        int documentFileListings() {
            return documentFileListings;
        }
    }
}
