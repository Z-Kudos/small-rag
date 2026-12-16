package com.smallrag.ragmcp.rag.archive;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.ObjectMapper;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * @author zjk
 */
class ArchiveSummaryIndexTest {

    @TempDir
    Path tempDir;

    private final ObjectMapper mapper = new ObjectMapper();

    @Test
    void rebuildsMissingIndexFromDocumentFiles() throws Exception {
        String first = "11111111-1111-1111-1111-111111111111";
        String second = "22222222-2222-2222-2222-222222222222";
        writeDocument(first, "第一段原文", "sig-1");
        writeDocument(second, "第二段原文", "sig-2");

        CountingIndex index = new CountingIndex(tempDir);
        index.ensureLoaded(this::documentFiles, this::readDocument);

        assertThat(index.summariesSorted())
                .extracting(ArchivedDocumentSummary::documentId)
                .containsExactly(first, second);
        assertThat(index.persistCount()).isEqualTo(1);
        assertThat(persistedIndex().get("version")).isEqualTo(1);
        assertThat(persistedFingerprints()).containsOnlyKeys(first, second);
    }

    @Test
    void rebuildsStaleIndexWhenFingerprintsDiffer() throws Exception {
        String documentId = "33333333-3333-3333-3333-333333333333";
        writeDocument(documentId, "原始文本", "sig-1");
        CountingIndex first = new CountingIndex(tempDir);
        first.ensureLoaded(this::documentFiles, this::readDocument);

        // 同 id 文件外部替换：id 集合不变，size+mtime 指纹变化必须触发重建
        writeDocument(documentId, "外部替换后的更长文本", "sig-2");
        CountingIndex reopened = new CountingIndex(tempDir);
        reopened.ensureLoaded(this::documentFiles, this::readDocument);

        assertThat(reopened.summariesSorted()).singleElement().satisfies(summary -> {
            assertThat(summary.chunkSignature()).isEqualTo("sig-2");
            assertThat(summary.textLength()).isEqualTo("外部替换后的更长文本".length());
        });
    }

    @Test
    void rebuildsIndexWhenIndexFileIsCorruptJson() throws Exception {
        String documentId = "45454545-4545-4545-8545-454545454545";
        writeDocument(documentId, "原文", "sig-original");
        CountingIndex first = new CountingIndex(tempDir);
        first.ensureLoaded(this::documentFiles, this::readDocument);

        Path indexFile = tempDir.resolve(".archive").resolve("index.json");
        Files.writeString(indexFile, "{corrupt");

        CountingIndex reopened = new CountingIndex(tempDir);
        reopened.ensureLoaded(this::documentFiles, this::readDocument);

        // 损坏索引按缺失处理并重建，而不是抛异常或把半损坏状态当作已加载
        assertThat(reopened.summariesSorted()).singleElement()
                .extracting(ArchivedDocumentSummary::chunkSignature)
                .isEqualTo("sig-original");
        assertThat(reopened.persistCount()).isEqualTo(1);
    }

    @Test
    void rebuildsIndexWhenDocumentEntryIsNull() throws Exception {
        String documentId = "56565656-5656-4656-8656-565656565656";
        writeDocument(documentId, "原文", "sig-original");
        CountingIndex first = new CountingIndex(tempDir);
        first.ensureLoaded(this::documentFiles, this::readDocument);

        Path indexFile = tempDir.resolve(".archive").resolve("index.json");
        Map<String, Object> index = readIndexMap(indexFile);
        @SuppressWarnings("unchecked")
        Map<String, Object> documents = (Map<String, Object>) index.get("documents");
        documents.put(documentId, null);
        Files.writeString(indexFile, mapper.writeValueAsString(index));

        CountingIndex reopened = new CountingIndex(tempDir);
        reopened.ensureLoaded(this::documentFiles, this::readDocument);

        // 条目为 null 的索引不能进入排序/统计路径（会 NPE）
        assertThat(reopened.summariesSorted()).singleElement()
                .extracting(ArchivedDocumentSummary::documentId)
                .isEqualTo(documentId);
        assertThat(reopened.persistCount()).isEqualTo(1);
    }

    @Test
    void rebuildsIndexWhenEntryDocumentIdIsNull() throws Exception {
        String documentId = "57575757-5757-4757-8757-575757575757";
        writeDocument(documentId, "原文", "sig-original");
        CountingIndex first = new CountingIndex(tempDir);
        first.ensureLoaded(this::documentFiles, this::readDocument);

        Path indexFile = tempDir.resolve(".archive").resolve("index.json");
        Map<String, Object> index = readIndexMap(indexFile);
        @SuppressWarnings("unchecked")
        Map<String, Object> documents = (Map<String, Object>) index.get("documents");
        @SuppressWarnings("unchecked")
        Map<String, Object> entry = new java.util.LinkedHashMap<>(
                (Map<String, Object>) documents.get(documentId));
        entry.put("documentId", null);
        documents.put(documentId, entry);
        Files.writeString(indexFile, mapper.writeValueAsString(index));

        CountingIndex reopened = new CountingIndex(tempDir);
        reopened.ensureLoaded(this::documentFiles, this::readDocument);

        // documentId 为 null 的条目会让排序 NPE：必须按损坏索引重建
        assertThat(reopened.summariesSorted()).singleElement()
                .extracting(ArchivedDocumentSummary::documentId)
                .isEqualTo(documentId);
        assertThat(reopened.persistCount()).isEqualTo(1);
    }

    @Test
    void rebuildsIndexWhenEntryIdDoesNotMatchItsKey() throws Exception {
        String documentId = "58585858-5858-4858-8858-585858585858";
        String otherId = "59595959-5959-4959-8959-595959595959";
        writeDocument(documentId, "原文", "sig-original");
        CountingIndex first = new CountingIndex(tempDir);
        first.ensureLoaded(this::documentFiles, this::readDocument);

        Path indexFile = tempDir.resolve(".archive").resolve("index.json");
        Map<String, Object> index = readIndexMap(indexFile);
        @SuppressWarnings("unchecked")
        Map<String, Object> documents = (Map<String, Object>) index.get("documents");
        @SuppressWarnings("unchecked")
        Map<String, Object> entry = new java.util.LinkedHashMap<>(
                (Map<String, Object>) documents.get(documentId));
        entry.put("documentId", otherId);
        documents.put(documentId, entry);
        Files.writeString(indexFile, mapper.writeValueAsString(index));

        CountingIndex reopened = new CountingIndex(tempDir);
        reopened.ensureLoaded(this::documentFiles, this::readDocument);

        // key 与内容错位：inconsistentIds 用 keySet 比较检测不到，必须在加载时拒绝
        assertThat(reopened.summariesSorted()).singleElement()
                .extracting(ArchivedDocumentSummary::documentId)
                .isEqualTo(documentId);
        assertThat(reopened.persistCount()).isEqualTo(1);
    }

    @Test
    void fingerprintDistinguishesSubMillisecondMtimeChange() throws Exception {
        String documentId = "5a5a5a5a-5a5a-4a5a-8a5a-5a5a5a5a5a5a";
        writeDocument(documentId, "原文", "sig-original");
        CountingIndex first = new CountingIndex(tempDir);
        first.ensureLoaded(this::documentFiles, this::readDocument);

        Path file = tempDir.resolve(documentId + ".json");
        FileTime nudged = FileTime.from(
                Files.getLastModifiedTime(file).toInstant().plusNanos(1_000));
        Files.setLastModifiedTime(file, nudged);
        Assumptions.assumeTrue(Files.getLastModifiedTime(file).equals(nudged),
                "文件系统 mtime 精度不足 1µs，跳过");

        CountingIndex reopened = new CountingIndex(tempDir);
        reopened.ensureLoaded(this::documentFiles, this::readDocument);

        // 毫秒指纹会漏掉 1µs 的同尺寸替换；纳秒指纹必须触发重建
        assertThat(reopened.persistCount()).isEqualTo(1);
    }

    @Test
    void rebuildsIndexWithUnknownVersion() throws Exception {
        String documentId = "44444444-4444-4444-4444-444444444444";
        writeDocument(documentId, "原文", "sig-original");
        CountingIndex first = new CountingIndex(tempDir);
        first.ensureLoaded(this::documentFiles, this::readDocument);

        Path indexFile = tempDir.resolve(".archive").resolve("index.json");
        Map<String, Object> index = readIndexMap(indexFile);
        index.put("version", 999);
        Files.writeString(indexFile, mapper.writeValueAsString(index));

        CountingIndex reopened = new CountingIndex(tempDir);
        reopened.ensureLoaded(this::documentFiles, this::readDocument);

        assertThat(reopened.summariesSorted()).singleElement()
                .extracting(ArchivedDocumentSummary::chunkSignature)
                .isEqualTo("sig-original");
        assertThat(reopened.persistCount()).isEqualTo(1);
    }

    @Test
    void retriesRebuildAfterPersistFailure() throws Exception {
        String documentId = "99999999-9999-4999-8999-999999999999";
        writeDocument(documentId, "原文", "sig-retry");
        FlakyIndex index = new FlakyIndex(tempDir);

        assertThatThrownBy(() -> index.ensureLoaded(this::documentFiles, this::readDocument))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("模拟落盘失败");

        // 失败的重建不得把索引标记为已加载：下一次调用必须重试并成功
        index.ensureLoaded(this::documentFiles, this::readDocument);

        assertThat(index.summariesSorted()).singleElement()
                .extracting(ArchivedDocumentSummary::chunkSignature)
                .isEqualTo("sig-retry");
        assertThat(index.persistCount()).isEqualTo(2);
        assertThat(persistedSignature(documentId)).isEqualTo("sig-retry");
    }

    @Test
    void retriesLoadAfterFileEnumerationFailure() throws Exception {
        String documentId = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa";
        writeDocument(documentId, "原文", "sig-enum");
        CountingIndex index = new CountingIndex(tempDir);

        assertThatThrownBy(() -> index.ensureLoaded(() -> {
            throw new IllegalStateException("枚举失败");
        }, this::readDocument)).isInstanceOf(IllegalStateException.class);

        index.ensureLoaded(this::documentFiles, this::readDocument);

        assertThat(index.summariesSorted()).singleElement()
                .extracting(ArchivedDocumentSummary::documentId)
                .isEqualTo(documentId);
    }

    @Test
    void enumerationFailureKeepsPersistedIndexAndRetries() throws Exception {
        String documentId = "eeeeeeee-eeee-4eee-8eee-eeeeeeeeeeee";
        writeDocument(documentId, "原文", "sig-keep");
        CountingIndex first = new CountingIndex(tempDir);
        first.ensureLoaded(this::documentFiles, this::readDocument);
        Path indexFile = tempDir.resolve(".archive").resolve("index.json");
        String persistedBefore = Files.readString(indexFile);

        CountingIndex reopened = new CountingIndex(tempDir);
        assertThatThrownBy(() -> reopened.ensureLoaded(() -> {
            throw new IllegalStateException("枚举失败: " + tempDir);
        }, this::readDocument)).isInstanceOf(IllegalStateException.class);

        // 枚举失败不得清空摘要并落盘空索引，也不得把索引标记为已加载
        assertThat(Files.readString(indexFile)).isEqualTo(persistedBefore);
        reopened.ensureLoaded(this::documentFiles, this::readDocument);
        assertThat(reopened.summariesSorted()).singleElement()
                .extracting(ArchivedDocumentSummary::chunkSignature)
                .isEqualTo("sig-keep");
    }

    @Test
    void readsPersistedIndexWhenFingerprintsMatch() throws Exception {
        String documentId = "55555555-5555-5555-5555-555555555555";
        writeDocument(documentId, "原文", "sig-original");
        CountingIndex first = new CountingIndex(tempDir);
        first.ensureLoaded(this::documentFiles, this::readDocument);

        // 在索引里写入哨兵（文档指纹不变）：读到哨兵说明没有从原文重建
        Path indexFile = tempDir.resolve(".archive").resolve("index.json");
        Map<String, Object> index = readIndexMap(indexFile);
        documentEntry(index, documentId).put("chunkSignature", "sentinel-from-index");
        Files.writeString(indexFile, mapper.writeValueAsString(index));

        AtomicInteger reads = new AtomicInteger();
        ArchiveSummaryIndex reopened = new ArchiveSummaryIndex(mapper, tempDir);
        reopened.ensureLoaded(this::documentFiles, path -> {
            reads.incrementAndGet();
            return readDocument(path);
        });

        assertThat(reopened.summariesSorted()).singleElement()
                .extracting(ArchivedDocumentSummary::chunkSignature)
                .isEqualTo("sentinel-from-index");
        assertThat(reads).hasValue(0);
    }

    @Test
    void batchesPersistCallsAcrossManyWrites() throws Exception {
        CountingIndex index = new CountingIndex(tempDir);
        index.ensureLoaded(List::of, path -> null);
        int afterRebuild = index.persistCount();

        for (int i = 0; i < 50; i++) {
            String documentId = documentId(i);
            writeDocument(documentId, "第 " + i + " 篇原文", "sig");
            Path file = tempDir.resolve(documentId + ".json");
            index.put(readDocument(file), file);
        }

        // 每 20 次写落盘一次：50 次写 = 2 次；摘要内存中立即可见
        assertThat(index.summariesSorted()).hasSize(50);
        assertThat(index.persistCount() - afterRebuild).isEqualTo(2);

        index.flush();
        assertThat(index.persistCount() - afterRebuild).isEqualTo(3);

        // 无变更时 flush 不重复写
        index.flush();
        assertThat(index.persistCount() - afterRebuild).isEqualTo(3);
    }

    @Test
    void flushOnDemandPersistsPendingWrites() throws Exception {
        String documentId = "66666666-6666-6666-6666-666666666666";
        writeDocument(documentId, "原文", "sig-1");
        ArchiveSummaryIndex index = new ArchiveSummaryIndex(mapper, tempDir);
        index.ensureLoaded(this::documentFiles, this::readDocument);
        assertThat(persistedSignature(documentId)).isEqualTo("sig-1");

        Path file = tempDir.resolve(documentId + ".json");
        ArchivedDocument updated = new ArchivedDocument(
                documentId, "原文", Map.of(), "sig-2", "2026-12-13T00:00:00Z");
        mapper.writeValue(file.toFile(), updated);
        index.put(updated, file);

        // 未到批量间隔：落盘的仍是旧摘要
        assertThat(persistedSignature(documentId)).isEqualTo("sig-1");
        index.flush();
        assertThat(persistedSignature(documentId)).isEqualTo("sig-2");
    }

    @Test
    void flushRetriesAfterPersistFailure() throws Exception {
        String documentId = "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb";
        writeDocument(documentId, "原文", "sig-flush");
        FailingFlushIndex index = new FailingFlushIndex(tempDir);
        index.ensureLoaded(this::documentFiles, this::readDocument);

        Path file = tempDir.resolve(documentId + ".json");
        ArchivedDocument updated = new ArchivedDocument(
                documentId, "原文", Map.of(), "sig-updated", "2026-12-13T00:00:00Z");
        mapper.writeValue(file.toFile(), updated);
        index.put(updated, file);

        // 第一次落盘失败（persist 返回 false）：脏标记与待写内容必须保留，下一次 flush 立即重试
        index.flush();
        index.flush();

        assertThat(index.persistCount()).isEqualTo(3);
        assertThat(persistedSignature(documentId)).isEqualTo("sig-updated");
    }

    @Test
    void rebuildsIndexWhenDocumentsAndFingerprintsDisagree() throws Exception {
        String documentId = "cccccccc-cccc-4ccc-8ccc-cccccccccccc";
        writeDocument(documentId, "原文", "sig-file");
        CountingIndex first = new CountingIndex(tempDir);
        first.ensureLoaded(this::documentFiles, this::readDocument);

        // 手动损坏的索引：documents 多出一个哨兵条目、fingerprints 与文件一致
        Path indexFile = tempDir.resolve(".archive").resolve("index.json");
        Map<String, Object> index = readIndexMap(indexFile);
        @SuppressWarnings("unchecked")
        Map<String, Object> documents = (Map<String, Object>) index.get("documents");
        documents.put("dddddddd-dddd-4ddd-8ddd-dddddddddddd",
                Map.of("documentId", "dddddddd-dddd-4ddd-8ddd-dddddddddddd",
                        "chunkSignature", "sentinel-from-index", "textLength", 1));
        Files.writeString(indexFile, mapper.writeValueAsString(index));

        CountingIndex reopened = new CountingIndex(tempDir);
        reopened.ensureLoaded(this::documentFiles, this::readDocument);

        // 条目集合不一致必须整体重建，而不是带着哨兵/半损坏状态被当作已加载
        assertThat(reopened.summariesSorted()).singleElement()
                .extracting(ArchivedDocumentSummary::chunkSignature)
                .isEqualTo("sig-file");
        assertThat(reopened.persistCount()).isEqualTo(1);
    }

    @Test
    void inconsistentIdsReportsSummariesMissingFromFilesAndViceVersa() throws Exception {
        String readableId = "77777777-7777-7777-7777-777777777777";
        String corruptId = "88888888-8888-8888-8888-888888888888";
        writeDocument(readableId, "可读原文", "sig");
        Files.writeString(tempDir.resolve(corruptId + ".json"), "{corrupt");

        ArchiveSummaryIndex index = new ArchiveSummaryIndex(mapper, tempDir);
        index.ensureLoaded(this::documentFiles, this::readDocument);

        // 损坏文件在重建时被静默跳过：摘要集合与文件集合不一致
        assertThat(index.summariesSorted())
                .extracting(ArchivedDocumentSummary::documentId)
                .containsExactly(readableId);
        assertThat(index.inconsistentIds(Set.of(readableId, corruptId)))
                .containsExactly(corruptId);
        assertThat(index.inconsistentIds(Set.of(readableId))).isEmpty();
    }

    @Test
    void persistedIndexWithSkippedCorruptFileIsReusedOnNextLoad() throws Exception {
        String readableId = "99999999-9999-4999-8999-999999999999";
        String corruptId = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa";
        writeDocument(readableId, "可读原文", "sig");
        Files.writeString(tempDir.resolve(corruptId + ".json"), "{corrupt");

        CountingIndex first = new CountingIndex(tempDir);
        first.ensureLoaded(this::documentFiles, this::readDocument);
        assertThat(first.persistCount()).isEqualTo(1);

        // 损坏文件仍存在：重建出的索引（documents ⊂ fingerprints）必须能复用，
        // 否则每次启动都会全量重读并重写索引
        AtomicInteger reads = new AtomicInteger();
        ArchiveSummaryIndex reopened = new ArchiveSummaryIndex(mapper, tempDir);
        reopened.ensureLoaded(this::documentFiles, path -> {
            reads.incrementAndGet();
            return readDocument(path);
        });

        assertThat(reads).hasValue(0);
        assertThat(reopened.summariesSorted())
                .extracting(ArchivedDocumentSummary::documentId)
                .containsExactly(readableId);
    }

    @Test
    void persistDoesNotRecreateDeletedArchiveDirectory() throws Exception {
        Path archiveDir = tempDir.resolve("vanished");
        Files.createDirectories(archiveDir);
        String documentId = "12121212-1212-4212-8212-121212121212";
        Path file = archiveDir.resolve(documentId + ".json");
        mapper.writeValue(file.toFile(), new ArchivedDocument(
                documentId, "原文", Map.of(), "sig-1", "2026-12-12T00:00:00Z"));
        CountingIndex index = new CountingIndex(archiveDir);
        index.ensureLoaded(() -> {
            try (var paths = Files.list(archiveDir)) {
                return paths.filter(Files::isRegularFile)
                        .filter(path -> path.getFileName().toString().endsWith(".json"))
                        .sorted()
                        .toList();
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        }, this::readDocument);
        index.put(new ArchivedDocument(
                documentId, "原文", Map.of(), "sig-2", "2026-12-12T00:00:00Z"), file);

        // 归档目录整体消失（卸载/误删）：落盘不得把目录复活出来
        try (var paths = Files.walk(archiveDir)) {
            for (Path path : paths.sorted(java.util.Comparator.reverseOrder()).toList()) {
                Files.delete(path);
            }
        }

        assertThat(index.persist()).isFalse();
        assertThat(Files.exists(archiveDir)).isFalse();
        assertThat(Files.exists(archiveDir.resolve(".archive"))).isFalse();
    }

    @Test
    void ensureLoadedKeepsSummariesWhenFilesVanishAfterFailedRebuild() throws Exception {
        String documentId = "23232323-2323-4232-8232-232323232323";
        writeDocument(documentId, "原文", "sig-keep");
        FlakyIndex index = new FlakyIndex(tempDir);
        // 首次重建在摘要已装入内存后落盘失败：loaded=false 但内存摘要非空（真实可达状态）
        assertThatThrownBy(() -> index.ensureLoaded(this::documentFiles, this::readDocument))
                .isInstanceOf(IllegalStateException.class);
        Path indexFile = tempDir.resolve(".archive").resolve("index.json");
        assertThat(indexFile).doesNotExist();

        // 卷暂时不可见：0 个文件而内存摘要非空，不得重建成空索引或落盘空索引
        Files.delete(tempDir.resolve(documentId + ".json"));
        index.ensureLoaded(this::documentFiles, this::readDocument);

        assertThat(index.summariesSorted())
                .extracting(ArchivedDocumentSummary::documentId)
                .containsExactly(documentId);
        assertThat(index.persistCount()).isEqualTo(1);
        assertThat(indexFile).doesNotExist();
    }

    @Test
    void reloadThenEnsureLoadedKeepsSummariesWhenVolumeIsInvisible() throws Exception {
        String first = "34343434-3434-4434-8434-343434343434";
        String second = "45454545-4545-4545-8545-454545454545";
        writeDocument(first, "第一段原文", "sig-1");
        writeDocument(second, "第二段原文", "sig-2");
        CountingIndex index = new CountingIndex(tempDir);
        index.ensureLoaded(this::documentFiles, this::readDocument);
        assertThat(index.persistCount()).isEqualTo(1);
        Path indexFile = tempDir.resolve(".archive").resolve("index.json");

        // 空挂载点：文档与索引文件都不可见，只剩空目录
        Files.delete(tempDir.resolve(first + ".json"));
        Files.delete(tempDir.resolve(second + ".json"));
        Files.delete(indexFile);
        index.reload();
        index.ensureLoaded(this::documentFiles, this::readDocument);

        // reload 丢弃的是“已加载”标记而非最后一版摘要：不可见卷不能把摘要清成空集
        assertThat(index.summariesSorted())
                .extracting(ArchivedDocumentSummary::documentId)
                .containsExactly(first, second);
        assertThat(index.persistCount()).isEqualTo(1);
        assertThat(indexFile).doesNotExist();

        // 卷恢复后同一实例应能重新加载（守卫分支不得把索引误标为已加载）
        writeDocument(first, "第一段原文", "sig-1");
        writeDocument(second, "第二段原文", "sig-2");
        index.ensureLoaded(this::documentFiles, this::readDocument);
        assertThat(index.summariesSorted())
                .extracting(ArchivedDocumentSummary::documentId)
                .containsExactly(first, second);
        assertThat(index.persistCount()).isEqualTo(2);
    }

    @Test
    void freshEmptyArchiveStartsWithEmptyIndex() throws Exception {
        CountingIndex index = new CountingIndex(tempDir);

        index.ensureLoaded(this::documentFiles, this::readDocument);

        // 新鲜安装没有内存摘要：空索引正常启动并落盘，不得被“不可见卷”守卫误拦
        assertThat(index.summariesSorted()).isEmpty();
        assertThat(index.persistCount()).isEqualTo(1);
        assertThat(persistedIndex().get("documents")).isEqualTo(Map.of());
        index.ensureLoaded(this::documentFiles, this::readDocument);
        assertThat(index.persistCount()).isEqualTo(1);
    }

    private void writeDocument(String documentId, String text, String signature) throws Exception {
        mapper.writeValue(tempDir.resolve(documentId + ".json").toFile(), new ArchivedDocument(
                documentId, text, Map.of("source", "test"), signature, "2026-12-12T00:00:00Z"));
    }

    private ArchivedDocument readDocument(Path path) {
        try {
            return mapper.readValue(path, ArchivedDocument.class);
        } catch (Exception e) {
            return null;
        }
    }

    private List<Path> documentFiles() {
        try (var paths = Files.list(tempDir)) {
            return paths.filter(Files::isRegularFile)
                    .filter(path -> path.getFileName().toString().endsWith(".json"))
                    .sorted()
                    .toList();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private Map<String, Object> persistedIndex() throws Exception {
        Path indexFile = tempDir.resolve(".archive").resolve("index.json");
        return readIndexMap(indexFile);
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> readIndexMap(Path indexFile) throws Exception {
        return mapper.readValue(Files.readString(indexFile), Map.class);
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> persistedFingerprints() throws Exception {
        return (Map<String, Object>) persistedIndex().get("fingerprints");
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> documentEntry(Map<String, Object> index, String documentId) {
        Map<String, Object> documents = (Map<String, Object>) index.get("documents");
        return (Map<String, Object>) documents.get(documentId);
    }

    private String persistedSignature(String documentId) throws Exception {
        return (String) documentEntry(persistedIndex(), documentId).get("chunkSignature");
    }

    private static String documentId(int index) {
        return String.format("%08d-0000-4000-8000-000000000000", index);
    }

    /**
     * 计数子类：把 {@code persist} 作为接缝统计索引实际落盘次数。
     */
    private static final class CountingIndex extends ArchiveSummaryIndex {

        private int persists;

        private CountingIndex(Path directory) {
            super(new ObjectMapper(), directory);
        }

        @Override
        boolean persist() {
            persists++;
            return super.persist();
        }

        private int persistCount() {
            return persists;
        }
    }

    /**
     * 第 2 次落盘失败的子类：验证失败后脏标记不被丢弃，下一次 flush 会重试。
     */
    private static final class FailingFlushIndex extends ArchiveSummaryIndex {

        private int persists;

        private FailingFlushIndex(Path directory) {
            super(new ObjectMapper(), directory);
        }

        @Override
        boolean persist() {
            persists++;
            if (persists == 2) {
                return false;
            }
            return super.persist();
        }

        private int persistCount() {
            return persists;
        }
    }

    /**
     * 首次落盘失败的子类：验证失败的重建不会被误记为已加载。
     */
    private static final class FlakyIndex extends ArchiveSummaryIndex {

        private int persists;

        private FlakyIndex(Path directory) {
            super(new ObjectMapper(), directory);
        }

        @Override
        boolean persist() {
            persists++;
            if (persists == 1) {
                throw new IllegalStateException("模拟落盘失败");
            }
            return super.persist();
        }

        private int persistCount() {
            return persists;
        }
    }
}
