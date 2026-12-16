package com.smallrag.ragmcp.rag.sources;

import com.smallrag.ragmcp.config.RagProperties;
import com.smallrag.ragmcp.rag.IndexActivityGuard;
import com.smallrag.ragmcp.rag.RagService;
import com.smallrag.ragmcp.rag.archive.DocumentArchive;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.WatchService;
import java.nio.file.attribute.FileTime;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * @author zjk
 */
class SourceSyncServiceTest {

    @TempDir
    Path tempDir;

    private final ObjectMapper objectMapper = JsonMapper.builder().build();

    private RagProperties properties;
    private RagService ragService;
    private IndexActivityGuard guard;
    private SourceSyncService service;
    private Path notes;
    private Path wiki;

    @BeforeEach
    void setUp() throws IOException {
        notes = Files.createDirectories(tempDir.resolve("notes"));
        wiki = Files.createDirectories(tempDir.resolve("wiki"));
        properties = new RagProperties();
        properties.setArchiveDir(tempDir.resolve("archive").toString());
        properties.getSources().setEnabled(true);
        properties.getSources().setDirectories(notes + "," + wiki);
        properties.getSources().setScanOnStartup(false);
        properties.getSources().setScanIntervalSeconds(0);

        ragService = mock(RagService.class);
        when(ragService.upsert(anyString(), anyString(), anyMap()))
                .thenAnswer(invocation -> new RagService.IngestResult(
                        invocation.getArgument(0), 1, 0));
        guard = new IndexActivityGuard();
        service = new SourceSyncService(ragService,
                new DocumentArchive(objectMapper, properties), properties,
                new SourceStateStore(objectMapper, properties), guard);
    }

    @AfterEach
    void tearDown() {
        service.shutdown();
    }

    @Test
    void importsMarkdownFromMultipleDirectories() throws Exception {
        write(notes, "a.md", "AAA");
        write(notes, "b.txt", "not markdown");
        write(notes, "node_modules/c.md", "excluded");
        write(notes, ".obsidian/d.md", "hidden");
        write(notes, ".hidden.md", "hidden file");
        write(notes, "sub/e.md", "EEE");
        write(wiki, "f.markdown", "FFF");
        write(wiki, "g.MD", "GGG");

        SourceSyncService.Summary summary = service.sync(false);

        assertThat(summary.discovered()).isEqualTo(4);
        assertThat(summary.indexed()).isEqualTo(4);
        assertThat(summary.failed()).isZero();
        assertThat(summary.truncated()).isFalse();
        verify(ragService, times(4)).upsert(anyString(), anyString(), anyMap());

        ArgumentCaptor<Map<String, String>> metadata = mapCaptor();
        verify(ragService).upsert(eq(SourceSyncService.documentIdFor("notes", "a.md")),
                eq("AAA"), metadata.capture());
        assertThat(metadata.getValue())
                .containsEntry(SourceSyncService.META_SOURCE_FILE, "a.md")
                .containsEntry(SourceSyncService.META_SOURCE_ROOT, "notes")
                .containsEntry(SourceSyncService.META_SOURCE_ROOT_PATH, notes.toString())
                .containsEntry("source", "notes/a.md")
                .containsKey(SourceSyncService.META_SOURCE_SHA256);
    }

    @Test
    void excludeRulesSkipMatchingFilesAndDirectories() throws Exception {
        properties.getSources().setExclude("drafts/**,**/generated/**");
        write(notes, "keep.md", "K");
        write(notes, "drafts/drop.md", "D");
        write(notes, "sub/generated/drop.md", "G");

        SourceSyncService.Summary summary = service.sync(false);

        assertThat(summary.discovered()).isEqualTo(1);
        assertThat(summary.indexed()).isEqualTo(1);
        verify(ragService, times(1)).upsert(anyString(), anyString(), anyMap());
        verify(ragService).upsert(
                eq(SourceSyncService.documentIdFor("notes", "keep.md")), eq("K"), anyMap());
    }

    @Test
    void incrementalRunSkipsUnchangedAndReindexesChangedFiles() throws Exception {
        Path file = write(notes, "a.md", "AAA");
        assertThat(service.sync(false).indexed()).isEqualTo(1);
        assertThat(service.sync(false).skipped()).isEqualTo(1);
        verify(ragService, times(1)).upsert(anyString(), anyString(), anyMap());

        Files.writeString(file, "changed", StandardCharsets.UTF_8);
        Files.setLastModifiedTime(file, FileTime.fromMillis(
                Files.getLastModifiedTime(file).toMillis() + 2_000));
        SourceSyncService.Summary updated = service.sync(false);
        assertThat(updated.updated()).isEqualTo(1);
        verify(ragService, times(2)).upsert(anyString(), anyString(), anyMap());

        // 只改 mtime、内容不变：SHA-256 命中后跳过，避免无谓 Embedding
        Files.setLastModifiedTime(file, FileTime.fromMillis(
                Files.getLastModifiedTime(file).toMillis() + 2_000));
        assertThat(service.sync(false).skipped()).isEqualTo(1);
        verify(ragService, times(2)).upsert(anyString(), anyString(), anyMap());

        assertThat(service.sync(true).updated()).isEqualTo(1);
        verify(ragService, times(3)).upsert(anyString(), anyString(), anyMap());
    }

    @Test
    void forceSyncDoesNotResurrectTombstonedFile() throws Exception {
        Path file = write(notes, "a.md", "AAA");
        assertThat(service.sync(false).indexed()).isEqualTo(1);
        String documentId = SourceSyncService.documentIdFor("notes", "a.md");
        service.removeFromState(documentId);

        // F-10-2 裁决：force 的契约是忽略指纹、绕过单轮上限，不是撤销删除；
        // 内容不变时墓碑必须压过 force（否则手动删除的文档被静默复活）
        SourceSyncService.Summary forced = service.sync(true);
        assertThat(forced.indexed()).isZero();
        assertThat(forced.updated()).isZero();
        verify(ragService, times(1)).upsert(anyString(), anyString(), anyMap());
        assertThat(new SourceStateStore(objectMapper, properties).load().state().ignored())
                .containsKey("notes::a.md");

        // 内容真正变化才清墓碑重新导入（ragService 是 mock、归档未写入，故计为新增）
        Files.writeString(file, "changed", StandardCharsets.UTF_8);
        Files.setLastModifiedTime(file, FileTime.fromMillis(
                Files.getLastModifiedTime(file).toMillis() + 2_000));
        assertThat(service.sync(false).indexed()).isEqualTo(1);
        verify(ragService, times(2)).upsert(anyString(), anyString(), anyMap());
    }

    @Test
    void deleteMissingOnlyRemovesFilesUnderScannedRoots() throws Exception {
        write(notes, "a.md", "AAA");
        write(notes, "b.md", "BBB");
        assertThat(service.sync(false).indexed()).isEqualTo(2);

        Files.delete(notes.resolve("a.md"));
        assertThat(service.sync(false).deleted()).isZero();
        verify(ragService, never()).delete(anyString());

        properties.getSources().setDeleteMissing(true);
        SourceSyncService.Summary summary = service.sync(false);
        assertThat(summary.deleted()).isEqualTo(1);
        verify(ragService).delete(SourceSyncService.documentIdFor("notes", "a.md"));
        verify(ragService, never()).delete(SourceSyncService.documentIdFor("notes", "b.md"));
    }

    @Test
    void duplicateOrNestedRootPathsFailSyncWithoutDeletingDocuments() throws Exception {
        Path file = write(notes, "a.md", "AAA");
        Files.createDirectories(notes.resolve("sub"));
        long size = Files.size(file);
        long modified = Files.getLastModifiedTime(file).toMillis();
        String sha = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                .digest("AAA".getBytes(StandardCharsets.UTF_8)));
        String now = java.time.Instant.now().toString();
        // 两个 label 都已索引过同一物理文件：修复前第二个 label 被第一个根遮蔽，
        // delete-missing 会把它当作“源文件已删除”
        Map<String, SourceStateStore.FileState> files = new java.util.LinkedHashMap<>();
        for (String label : List.of("first", "second")) {
            files.put(label + "::a.md", new SourceStateStore.FileState(
                    SourceSyncService.documentIdFor(label, "a.md"), label, notes.toString(),
                    "a.md", size, modified, sha, now));
        }
        new SourceStateStore(objectMapper, properties)
                .save(new SourceStateStore.State(files, Map.of()));
        properties.getSources().setDeleteMissing(true);

        for (String directories : List.of(
                "first=" + notes + ",second=" + notes,
                "first=" + notes + ",second=" + notes.resolve("sub"))) {
            properties.getSources().setDirectories(directories);

            assertThatThrownBy(() -> service.sync(false))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("重复或嵌套");
            assertThat(service.status().lastError()).contains("重复或嵌套");
        }

        // 拒绝发生在扫描之前：不得删除任何文档，已有状态也保持不动，由运维重新配置
        verify(ragService, never()).delete(anyString());
        assertThat(new SourceStateStore(objectMapper, properties).load().state().files())
                .containsKeys("first::a.md", "second::a.md");
    }

    @Test
    void syncFailureRedactsSecretsInLastError() {
        // I-1：lastError 经 rag_sync_status 返回，sync() 写入点即须脱敏 rootMessage。
        // 以归档 listSummaries 抛含密钥根因的异常触发 doSync 逃逸（状态文件缺失时 loadState 走归档枚举）
        DocumentArchive failingArchive = mock(DocumentArchive.class);
        when(failingArchive.isEnabled()).thenReturn(true);
        when(failingArchive.listSummaries()).thenThrow(new RuntimeException("outer",
                new IllegalStateException(
                        "connect http://user:s3cr3t99@host/v1 failed auth sk-secretvalue1")));
        SourceSyncService failing = new SourceSyncService(ragService, failingArchive,
                properties, new SourceStateStore(objectMapper, properties), guard);
        try {
            assertThatThrownBy(() -> failing.sync(false))
                    .isInstanceOf(RuntimeException.class);

            assertThat(failing.status().lastError())
                    .contains("***@host")
                    .doesNotContain("s3cr3t99")
                    .doesNotContain("sk-secretvalue1");
        } finally {
            failing.shutdown();
        }
    }

    @Test
    void symlinkedRootImportsFilesAndDeleteMissingKeepsThem() throws Exception {
        Path real = Files.createDirectories(tempDir.resolve("real-notes"));
        write(real, "a.md", "AAA");
        Path link = tempDir.resolve("notes-link");
        try {
            Files.createSymbolicLink(link, real);
        } catch (UnsupportedOperationException | IOException e) {
            org.junit.jupiter.api.Assumptions.assumeTrue(false, "平台不支持符号链接: " + e);
        }
        properties.getSources().setDirectories(link.toString());

        SourceSyncService.Summary first = service.sync(false);

        assertThat(first.indexed()).isEqualTo(1);
        verify(ragService).upsert(eq(SourceSyncService.documentIdFor("notes-link", "a.md")),
                eq("AAA"), anyMap());
        // 状态键保持配置的根路径：换成真实路径会让既有状态在下一轮全部变成“已消失”
        assertThat(new SourceStateStore(objectMapper, properties).load().state().files()
                .get("notes-link::a.md").rootPath()).isEqualTo(link.toString());

        properties.getSources().setDeleteMissing(true);
        SourceSyncService.Summary second = service.sync(false);

        assertThat(second.deleted()).isZero();
        verify(ragService, never()).delete(anyString());
    }

    @Test
    void brokenSymlinkRootDoesNotDeleteMissingDocuments() throws Exception {
        write(notes, "a.md", "AAA");
        assertThat(service.sync(false).indexed()).isEqualTo(1);

        Path link = tempDir.resolve("broken-link");
        try {
            Files.createSymbolicLink(link, tempDir.resolve("missing"));
        } catch (UnsupportedOperationException | IOException e) {
            org.junit.jupiter.api.Assumptions.assumeTrue(false, "平台不支持符号链接: " + e);
        }
        properties.getSources().setDirectories(link.toString());
        properties.getSources().setDeleteMissing(true);

        SourceSyncService.Summary summary = service.sync(false);

        // 坏链接根未成功扫描：不得按 delete-missing 清掉上一轮索引的文档
        assertThat(summary.discovered()).isZero();
        assertThat(summary.deleted()).isZero();
        verify(ragService, never()).delete(anyString());
    }

    @Test
    void emptyRootWithNoEntriesSkipsDeleteMissing() throws Exception {
        write(notes, "a.md", "AAA");
        assertThat(service.sync(false).indexed()).isEqualTo(1);
        properties.getSources().setDeleteMissing(true);
        // 根目录仍存在但无任何目录项（如 bind mount 失败）：不得把该根下的状态整根删除
        Files.delete(notes.resolve("a.md"));

        SourceSyncService.Summary summary = service.sync(false);

        assertThat(summary.deleted()).isZero();
        verify(ragService, never()).delete(anyString());
    }

    @Test
    void emptyRootKeepsTombstoneSoManuallyDeletedDocumentDoesNotRevive() throws Exception {
        Path file = write(notes, "a.md", "AAA");
        assertThat(service.sync(false).indexed()).isEqualTo(1);
        String documentId = SourceSyncService.documentIdFor("notes", "a.md");
        service.removeFromState(documentId);
        // 模拟挂载失败：根目录仍存在但没有任何目录项
        Files.delete(file);
        properties.getSources().setDeleteMissing(true);

        service.sync(false);

        // 墓碑只存在于状态文件里：空根时清掉它，挂载恢复后文档会被重新导入
        assertThat(new SourceStateStore(objectMapper, properties).load().state().ignored())
                .containsKey("notes::a.md");

        write(notes, "a.md", "AAA");
        SourceSyncService.Summary restored = service.sync(false);
        assertThat(restored.indexed()).isZero();
        assertThat(restored.skipped()).isEqualTo(1);
    }

    @Test
    void rootEmptiedByUserStillCleansUp() throws Exception {
        write(notes, "a.md", "AAA");
        assertThat(service.sync(false).indexed()).isEqualTo(1);
        properties.getSources().setDeleteMissing(true);
        // 根目录有目录项（子目录）但没有候选文件：是用户清空而非挂载失败，必须正常清理
        Files.delete(notes.resolve("a.md"));
        Files.createDirectories(notes.resolve("empty-sub"));

        SourceSyncService.Summary summary = service.sync(false);

        assertThat(summary.deleted()).isEqualTo(1);
        verify(ragService).delete(SourceSyncService.documentIdFor("notes", "a.md"));
    }

    @Test
    void partialRootScanDoesNotDeleteMissingFiles() throws Exception {
        org.junit.jupiter.api.Assumptions.assumeTrue(
                FileSystems.getDefault().supportedFileAttributeViews().contains("posix"),
                "需要 POSIX 权限");
        write(notes, "a.md", "AAA");
        write(notes, "b.md", "BBB");
        assertThat(service.sync(false).indexed()).isEqualTo(2);
        properties.getSources().setDeleteMissing(true);

        // 根目录仍有一个可读候选（b.md），但 blocked/ 无法遍历 -> partial root 且非空。
        // 若根为空，"空根保护"会先跳过删除，本用例就无法区分 partialRoots 是否生效。
        Path blocked = Files.createDirectories(notes.resolve("blocked"));
        write(blocked, "inside.md", "X");
        java.util.Set<java.nio.file.attribute.PosixFilePermission> original =
                Files.getPosixFilePermissions(blocked);
        Files.setPosixFilePermissions(blocked,
                java.nio.file.attribute.PosixFilePermissions.fromString("---------"));
        try {
            org.junit.jupiter.api.Assumptions.assumeFalse(Files.isReadable(blocked),
                    "当前用户不受文件权限限制（如 root），无法制造部分扫描");
            Files.delete(notes.resolve("a.md"));

            SourceSyncService.Summary summary = service.sync(false);

            // b.md 仍被发现：证明根目录非空，删除决策只可能由 partialRoots 拦截
            assertThat(summary.discovered()).isEqualTo(1);
            // 扫描不完整时删除检测必须整体跳过：a.md 的旧状态不得被删
            assertThat(summary.deleted()).isZero();
            verify(ragService, never()).delete(anyString());
        } finally {
            Files.setPosixFilePermissions(blocked, original);
        }
    }

    @Test
    void blankedIndexedFileRemovesOldDocument() throws Exception {
        Path file = write(notes, "a.md", "AAA");
        assertThat(service.sync(false).indexed()).isEqualTo(1);
        String documentId = SourceSyncService.documentIdFor("notes", "a.md");

        Files.writeString(file, " \n\t", StandardCharsets.UTF_8);
        Files.setLastModifiedTime(file, FileTime.fromMillis(
                Files.getLastModifiedTime(file).toMillis() + 2_000));
        SourceSyncService.Summary summary = service.sync(false);

        assertThat(summary.deleted()).isEqualTo(1);
        verify(ragService).delete(documentId);

        // 状态条目已移除：下一轮不会再次尝试导入或删除
        SourceSyncService.Summary next = service.sync(false);
        assertThat(next.indexed()).isZero();
        assertThat(next.updated()).isZero();
        verify(ragService, times(1)).upsert(anyString(), anyString(), anyMap());
        verify(ragService, times(1)).delete(anyString());
    }

    @Test
    void repeatedRemoveFromStateRecognizesExistingTombstone() throws Exception {
        write(notes, "a.md", "AAA");
        assertThat(service.sync(false).indexed()).isEqualTo(1);
        String documentId = SourceSyncService.documentIdFor("notes", "a.md");

        assertThat(service.removeFromState(documentId)).isTrue();
        // T4 附带项：重复 rag_delete 时文档条目已被墓碑取代；
        // 不得再 WARN「找不到文档无法留墓碑」并回 false——墓碑已在，删除回执应为 true
        assertThat(service.removeFromState(documentId)).isTrue();
        assertThat(new SourceStateStore(objectMapper, properties).load().state().ignored())
                .containsKey("notes::a.md");
    }

    @Test
    void blankTombstonedFileKeepsTombstoneInsteadOfReimport() throws Exception {
        Path file = write(notes, "a.md", "AAA");
        assertThat(service.sync(false).indexed()).isEqualTo(1);
        String documentId = SourceSyncService.documentIdFor("notes", "a.md");
        service.removeFromState(documentId);

        Files.writeString(file, " \n\t", StandardCharsets.UTF_8);
        Files.setLastModifiedTime(file, FileTime.fromMillis(
                Files.getLastModifiedTime(file).toMillis() + 2_000));
        SourceSyncService.Summary summary = service.sync(false);

        // 先判空白再摘墓碑：墓碑文件变空不得丢失墓碑（否则恢复内容会被当成新文件重导）
        assertThat(summary.indexed()).isZero();
        assertThat(summary.updated()).isZero();
        assertThat(summary.skipped()).isEqualTo(1);
        verify(ragService, times(1)).upsert(anyString(), anyString(), anyMap());
        assertThat(new SourceStateStore(objectMapper, properties).load().state().ignored())
                .containsKey("notes::a.md");
    }

    @Test
    void syncDoesNotClearForeignInterruptFlag() throws Exception {
        write(notes, "a.md", "AAA");
        Thread.currentThread().interrupt();
        try {
            service.sync(false);
            assertThat(Thread.currentThread().isInterrupted()).isTrue();
        } finally {
            Thread.interrupted();
        }
    }

    @Test
    void skipsFilesLargerThanConfiguredLimit() throws Exception {
        properties.getSources().setMaxFileBytes(4);
        write(notes, "a.md", "12345");

        SourceSyncService.Summary summary = service.sync(false);

        assertThat(summary.indexed()).isZero();
        assertThat(summary.skipped()).isEqualTo(1);
        verify(ragService, never()).upsert(anyString(), anyString(), anyMap());
    }

    @Test
    void maxFileBytesAllowsExactlyTheLimit() throws Exception {
        properties.getSources().setMaxFileBytes(4);
        write(notes, "at-limit.md", "1234");
        write(notes, "over-limit.md", "12345");

        SourceSyncService.Summary summary = service.sync(false);

        // 边界是“超过才跳过”：恰好等于上限必须导入，多 1 字节才跳过
        assertThat(summary.indexed()).isEqualTo(1);
        assertThat(summary.skipped()).isEqualTo(1);
        verify(ragService).upsert(
                eq(SourceSyncService.documentIdFor("notes", "at-limit.md")), eq("1234"), anyMap());
        verify(ragService, never()).upsert(
                eq(SourceSyncService.documentIdFor("notes", "over-limit.md")), anyString(), anyMap());
    }

    @Test
    void maxFilesPerScanLimitsChangedDocumentsPerRun() throws Exception {
        properties.getSources().setMaxFilesPerScan(1);
        write(notes, "a.md", "AAA");
        write(notes, "b.md", "BBB");
        write(notes, "c.md", "CCC");

        SourceSyncService.Summary first = service.sync(false);
        assertThat(first.indexed()).isEqualTo(1);
        assertThat(first.truncated()).isTrue();

        SourceSyncService.Summary second = service.sync(false);
        assertThat(second.indexed()).isEqualTo(1);
        assertThat(second.skipped()).isEqualTo(1);

        SourceSyncService.Summary third = service.sync(false);
        assertThat(third.indexed()).isEqualTo(1);
        assertThat(third.truncated()).isFalse();
        verify(ragService, times(3)).upsert(anyString(), anyString(), anyMap());
    }

    @Test
    void maxFilesPerScanTruncationDoesNotDeleteUnprocessedFiles() throws Exception {
        write(notes, "a.md", "AAA");
        write(notes, "b.md", "BBB");
        assertThat(service.sync(false).indexed()).isEqualTo(2);

        properties.getSources().setMaxFilesPerScan(1);
        properties.getSources().setDeleteMissing(true);
        write(notes, "a.md", "AAA-changed");
        write(notes, "b.md", "BBB-changed");

        SourceSyncService.Summary summary = service.sync(false);

        assertThat(summary.truncated()).isTrue();
        // seenKeys 来自完整扫描而不是“本轮已处理”：被截断的 b.md 不得被当成已删除
        verify(ragService, never()).delete(anyString());
        assertThat(summary.deleted()).isZero();
    }

    @Test
    void rejectsWhenReindexActivityIsRunning() {
        IndexActivityGuard.Lease lease =
                guard.tryAcquire(IndexActivityGuard.reindex("task-1")).orElseThrow();
        try {
            assertThatThrownBy(() -> service.sync(false))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("其他索引任务");
        } finally {
            guard.release(lease);
        }
    }

    @Test
    void syncLeaseBusyRecordsLastErrorAndReschedules() throws Exception {
        ScheduledExecutorService scheduler = mock(ScheduledExecutorService.class);
        SourceSyncService scheduled = new SourceSyncService(ragService,
                new DocumentArchive(objectMapper, properties), properties,
                new SourceStateStore(objectMapper, properties), guard, scheduler);
        try {
            IndexActivityGuard.Lease lease =
                    guard.tryAcquire(IndexActivityGuard.reindex("task-1")).orElseThrow();
            try {
                assertThat(scheduled.syncAsync(false).accepted()).isTrue();
                ArgumentCaptor<Runnable> queued = ArgumentCaptor.forClass(Runnable.class);
                verify(scheduler).execute(queued.capture());
                // 执行排队的扫描：活动锁被重建任务占用 -> 记录 lastError 并延迟重排
                queued.getValue().run();

                assertThat(scheduled.status().lastError()).contains("其他索引任务");
                verify(scheduler).schedule(any(Runnable.class), eq(30L), eq(TimeUnit.SECONDS));
            } finally {
                guard.release(lease);
            }
        } finally {
            scheduled.shutdown();
        }
    }

    @Test
    void duplicateRootLabelsAreRejected() {
        properties.getSources().setDirectories("dup=" + notes + ",dup=" + wiki);

        assertThatThrownBy(() -> service.sync(false))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("label 重复");
        verify(ragService, never()).upsert(anyString(), anyString(), anyMap());
    }

    @Test
    void rebuildsIncrementalStateFromArchiveWhenStateFileIsMissing() throws Exception {
        write(notes, "a.md", "AAA");
        archiveSourceFile(notes, "notes", "a.md", "AAA");

        SourceSyncService.Summary summary = service.sync(false);

        assertThat(summary.skipped()).isEqualTo(1);
        assertThat(summary.indexed()).isZero();
        verify(ragService, never()).upsert(anyString(), anyString(), anyMap());
    }

    @Test
    void corruptedStateFileRebuildsFromArchiveInsteadOfDuplicating() throws Exception {
        write(notes, "a.md", "AAA");
        archiveSourceFile(notes, "notes", "a.md", "AAA");
        Path stateFile = new SourceStateStore(objectMapper, properties).path();
        Files.createDirectories(stateFile.getParent());
        Files.writeString(stateFile, "{not-json", StandardCharsets.UTF_8);

        SourceSyncService.Summary summary = service.sync(false);

        // 损坏状态按缺失处理：从归档元数据重建指纹后跳过未变更文件，而不是重复切分
        assertThat(summary.indexed()).isZero();
        assertThat(summary.skipped()).isEqualTo(1);
        verify(ragService, never()).upsert(anyString(), anyString(), anyMap());
        assertThat(new SourceStateStore(objectMapper, properties).load().present()).isTrue();
    }

    /** 按目录导入写入归档时的同一套 source_* 元数据归档一篇源文件（模拟上一轮成功导入）。 */
    private String archiveSourceFile(Path root, String label, String relative, String content)
            throws Exception {
        Path file = root.resolve(relative);
        long size = Files.size(file);
        long modified = Files.getLastModifiedTime(file).toMillis();
        String sha256 = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                .digest(content.getBytes(StandardCharsets.UTF_8)));
        String documentId = SourceSyncService.documentIdFor(label, relative);
        Map<String, String> metadata = Map.of(
                SourceSyncService.META_SOURCE_KEY, label + "::" + relative,
                SourceSyncService.META_SOURCE_ROOT, label,
                SourceSyncService.META_SOURCE_ROOT_PATH, root.toString(),
                SourceSyncService.META_SOURCE_FILE, relative,
                SourceSyncService.META_SOURCE_SIZE, Long.toString(size),
                SourceSyncService.META_SOURCE_MTIME, Long.toString(modified),
                SourceSyncService.META_SOURCE_SHA256, sha256);
        new DocumentArchive(objectMapper, properties).save(documentId, content, metadata, null);
        return documentId;
    }

    @Test
    void usesExplicitRootLabelForDocumentId() throws Exception {
        properties.getSources().setDirectories("knowledge=" + notes);
        write(notes, "a.md", "AAA");

        service.sync(false);

        verify(ragService).upsert(
                eq(SourceSyncService.documentIdFor("knowledge", "a.md")),
                eq("AAA"), anyMap());
    }

    @Test
    void deleteOrphanRootsRemovesDocumentsFromRemovedLabels() throws Exception {
        write(notes, "a.md", "AAA");
        service.sync(false);
        String documentId = SourceSyncService.documentIdFor("notes", "a.md");

        properties.getSources().setDirectories("wiki=" + wiki);
        properties.getSources().setDeleteOrphanRoots(true);
        SourceSyncService.Summary summary = service.sync(false);

        assertThat(summary.deleted()).isEqualTo(1);
        verify(ragService).delete(documentId);
    }

    @Test
    void manualDeleteIsNotReimportedUntilContentChanges() throws Exception {
        Path file = write(notes, "a.md", "AAA");
        service.sync(false);
        String documentId = SourceSyncService.documentIdFor("notes", "a.md");
        verify(ragService).upsert(eq(documentId), eq("AAA"), anyMap());

        service.removeFromState(documentId);
        SourceSyncService.Summary afterDelete = service.sync(false);
        assertThat(afterDelete.indexed()).isZero();
        assertThat(afterDelete.updated()).isZero();
        verify(ragService, times(1)).upsert(eq(documentId), anyString(), anyMap());

        Files.writeString(file, "changed", StandardCharsets.UTF_8);
        Files.setLastModifiedTime(file, FileTime.fromMillis(
                Files.getLastModifiedTime(file).toMillis() + 2_000));
        SourceSyncService.Summary afterChange = service.sync(false);
        assertThat(afterChange.indexed()).isEqualTo(1);
        verify(ragService, times(2)).upsert(eq(documentId), anyString(), anyMap());
    }

    @Test
    void manualDeleteLeavesTombstoneWhenStateFileIsMissing() throws Exception {
        write(notes, "a.md", "AAA");
        service.sync(false);
        String documentId = SourceSyncService.documentIdFor("notes", "a.md");
        verify(ragService, times(1)).upsert(eq(documentId), anyString(), anyMap());

        // 模拟 MCP 手动删除（归档已删）后又丢失了目录导入状态文件
        Files.deleteIfExists(new SourceStateStore(objectMapper, properties).path());
        Files.deleteIfExists(tempDir.resolve("archive").resolve(documentId + ".json"));
        // 重建服务，丢弃内存中的归档摘要缓存
        service = new SourceSyncService(ragService, new DocumentArchive(objectMapper, properties),
                properties, new SourceStateStore(objectMapper, properties), guard);

        // 状态缺失时必须扫描源目录反查文件指纹并写墓碑，否则下一轮会复活
        service.removeFromState(documentId);

        SourceSyncService.Summary afterDelete = service.sync(false);
        assertThat(afterDelete.indexed()).isZero();
        assertThat(afterDelete.updated()).isZero();
        verify(ragService, times(1)).upsert(eq(documentId), anyString(), anyMap());
    }

    @Test
    void stateReappearingBeforeTombstoneSaveIsMergedNotClobbered() throws Exception {
        write(notes, "a.md", "AAA");
        String documentId = SourceSyncService.documentIdFor("notes", "a.md");
        SourceStateStore store = org.mockito.Mockito.spy(new SourceStateStore(objectMapper, properties));
        SourceStateStore.FileState concurrent = new SourceStateStore.FileState(
                "concurrent-doc", "wiki", wiki.toString(), "x.md", 1, 1, "sha", "now");
        // 第一次 load：状态缺失；保存前复查：并发同步已写入状态
        when(store.load()).thenReturn(
                new SourceStateStore.Snapshot(SourceStateStore.State.empty(), false),
                new SourceStateStore.Snapshot(new SourceStateStore.State(
                        Map.of("wiki::x.md", concurrent), Map.of()), true));
        SourceSyncService raceService = new SourceSyncService(ragService,
                new DocumentArchive(objectMapper, properties), properties, store, guard);

        raceService.removeFromState(documentId);

        ArgumentCaptor<SourceStateStore.State> saved = ArgumentCaptor.forClass(SourceStateStore.State.class);
        verify(store).save(saved.capture());
        assertThat(saved.getValue().files()).containsKey("wiki::x.md");
        assertThat(saved.getValue().ignored()).containsKey("notes::a.md");
    }

    @Test
    void tombstoneLoadMergeAndSaveRunUnderStateStoreMonitor() throws Exception {
        write(notes, "a.md", "AAA");
        String documentId = SourceSyncService.documentIdFor("notes", "a.md");
        MonitorProbeStateStore store = new MonitorProbeStateStore(objectMapper, properties);
        SourceSyncService lockedService = new SourceSyncService(ragService,
                new DocumentArchive(objectMapper, properties), properties, store, guard);

        lockedService.removeFromState(documentId);

        // “复查 load + 合并 + save”必须在 stateStore 监视器内完成，缩小并发覆盖窗口
        assertThat(store.loadHeld.get()).isTrue();
        assertThat(store.saveHeld.get()).isTrue();
        assertThat(store.saved.ignored()).containsKey("notes::a.md");
    }

    /**
     * 去掉 synchronized 的探针：覆盖方法不加锁，因此 {@link Thread#holdsLock} 只会在
     * 调用方（生产代码）自己持有监视器时为真。
     */
    private static final class MonitorProbeStateStore extends SourceStateStore {

        private final java.util.concurrent.atomic.AtomicBoolean loadHeld =
                new java.util.concurrent.atomic.AtomicBoolean();
        private final java.util.concurrent.atomic.AtomicBoolean saveHeld =
                new java.util.concurrent.atomic.AtomicBoolean();
        private SourceStateStore.State saved = SourceStateStore.State.empty();

        private MonitorProbeStateStore(ObjectMapper objectMapper, RagProperties properties) {
            super(objectMapper, properties);
        }

        @Override
        public Snapshot load() {
            loadHeld.set(Thread.holdsLock(this));
            return new Snapshot(State.empty(), false);
        }

        @Override
        public void save(State state) {
            saveHeld.set(Thread.holdsLock(this));
            saved = state;
            super.save(state);
        }
    }

    @Test
    void stateMissingAndNoMatchingSourceFileReturnsTrueWithoutWarningOrSave() {
        SourceStateStore store = org.mockito.Mockito.spy(new SourceStateStore(objectMapper, properties));
        when(store.load()).thenReturn(
                new SourceStateStore.Snapshot(SourceStateStore.State.empty(), false));
        SourceSyncService noStateService = new SourceSyncService(ragService,
                new DocumentArchive(objectMapper, properties), properties, store, guard);

        // 源目录无匹配文件：属于“非目录导入文档”，无需墓碑 → true，只记 debug，不写状态
        java.util.concurrent.atomic.AtomicBoolean tombstoned =
                new java.util.concurrent.atomic.AtomicBoolean();
        List<String> warnings = captureWarnLog(() -> tombstoned.set(noStateService.removeFromState(
                java.util.UUID.randomUUID().toString())));

        assertThat(tombstoned).isTrue();
        assertThat(warnings).isEmpty();
        verify(store, never()).save(org.mockito.ArgumentMatchers.any());
    }

    @Test
    void documentNotInStateReturnsTrueWithoutWarning() {
        // F-10-8：状态存在但没有该文档（常见于 rag_ingest 等非目录导入）→ 无需墓碑，不再误告警
        SourceStateStore store = org.mockito.Mockito.spy(new SourceStateStore(objectMapper, properties));
        SourceStateStore.FileState other = new SourceStateStore.FileState(
                "other-doc", "notes", notes.toString(), "other.md", 1, 1, "sha", "now");
        when(store.load()).thenReturn(new SourceStateStore.Snapshot(
                new SourceStateStore.State(Map.of("notes::other.md", other), Map.of()), true));
        SourceSyncService local = new SourceSyncService(ragService,
                new DocumentArchive(objectMapper, properties), properties, store, guard);

        java.util.concurrent.atomic.AtomicBoolean tombstoned =
                new java.util.concurrent.atomic.AtomicBoolean();
        List<String> warnings = captureWarnLog(() -> tombstoned.set(
                local.removeFromState(java.util.UUID.randomUUID().toString())));

        assertThat(tombstoned).isTrue();
        assertThat(warnings).isEmpty();
        verify(store, never()).save(any());
    }

    /** 捕获 {@link SourceSyncService} 的 WARN 及以上日志文本；供“不得误告警”的判别用例共用。 */
    private static List<String> captureWarnLog(Runnable action) {
        ch.qos.logback.classic.Logger logger = (ch.qos.logback.classic.Logger)
                org.slf4j.LoggerFactory.getLogger(SourceSyncService.class);
        ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent> appender =
                new ch.qos.logback.core.read.ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        try {
            action.run();
        } finally {
            logger.detachAppender(appender);
            appender.stop();
        }
        return appender.list.stream()
                .filter(event -> event.getLevel()
                        .isGreaterOrEqual(ch.qos.logback.classic.Level.WARN))
                .map(ch.qos.logback.classic.spi.ILoggingEvent::getFormattedMessage)
                .toList();
    }

    @Test
    void removeFromStateSkipsStateStoreWhenSourcesDisabledAndStillTombstonesWhenEnabled()
            throws Exception {
        properties.getSources().setEnabled(false);
        SourceStateStore store =
                org.mockito.Mockito.spy(new SourceStateStore(objectMapper, properties));
        SourceSyncService local = new SourceSyncService(ragService,
                new DocumentArchive(objectMapper, properties), properties, store, guard);
        try {
            // 目录导入未启用：既没有源状态也没有源文件，不得读状态、不得写墓碑
            local.removeFromState(java.util.UUID.randomUUID().toString());

            verify(store, never()).load();
            verify(store, never()).save(any());
            assertThat(store.path()).doesNotExist();

            // 启用后行为不变：手动删除仍写墓碑，源文件内容不变时不再重导
            properties.getSources().setEnabled(true);
            write(notes, "a.md", "AAA");
            local.sync(false);
            String documentId = SourceSyncService.documentIdFor("notes", "a.md");

            local.removeFromState(documentId);

            assertThat(store.load().state().ignored()).containsKey("notes::a.md");
        } finally {
            local.shutdown();
        }
    }

    @Test
    void watcherFailureClosesWatchService() throws Exception {
        properties.getSources().setDirectories("dup=" + notes + ",dup=" + wiki);
        WatchService watchService = mock(WatchService.class);

        service.startWatcher(properties.getSources(), watchService);

        verify(watchService).close();
    }

    @Test
    void syncAsyncRunsInBackground() throws Exception {
        write(notes, "a.md", "AAA");

        SourceSyncService.Accepted accepted = service.syncAsync(false);

        assertThat(accepted.accepted()).isTrue();
        SourceSyncService.Status status = awaitLastRun(5);
        assertThat(status.lastRun().indexed()).isEqualTo(1);
        assertThat(status.lastTrigger()).isEqualTo("手动");
    }

    @Test
    void syncAsyncForceReindexesUnchangedFiles() throws Exception {
        write(notes, "a.md", "AAA");
        assertThat(service.sync(false).indexed()).isEqualTo(1);

        // force=true 必须透传到异步扫描：未变更文件也要重新切分（此前被丢弃为增量）
        assertThat(service.syncAsync(true).accepted()).isTrue();
        awaitLastRun(5);
        // awaitLastRun 可能先拿到上一轮同步结果，继续等到本轮 updated 出现
        SourceSyncService.Status status = awaitUpdated(1, 15);
        assertThat(status.lastRun().updated()).isEqualTo(1);
        verify(ragService, times(2)).upsert(anyString(), anyString(), anyMap());
    }

    @Test
    void syncAsyncForceRequestedDuringRunningScanIsNotLost() throws Exception {
        write(notes, "a.md", "AAA");
        java.util.concurrent.CountDownLatch upsertEntered = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch releaseUpsert = new java.util.concurrent.CountDownLatch(1);
        when(ragService.upsert(anyString(), anyString(), anyMap())).thenAnswer(invocation -> {
            upsertEntered.countDown();
            releaseUpsert.await(10, java.util.concurrent.TimeUnit.SECONDS);
            return new RagService.IngestResult(invocation.getArgument(0), 1, 0);
        });

        assertThat(service.syncAsync(false).accepted()).isTrue();
        assertThat(upsertEntered.await(5, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
        // 扫描运行中请求 force：已在运行则排队补扫，force 升级不得在补扫调度时丢失
        SourceSyncService.Accepted busy = service.syncAsync(true);
        // F-10-6：未受理回执须说明“已登记为补扫”，而不是笼统的已在运行
        assertThat(busy.accepted()).isFalse();
        assertThat(busy.message()).contains("补扫");
        releaseUpsert.countDown();

        awaitLastRun(5);
        SourceSyncService.Status status = awaitUpdated(1, 15);
        assertThat(status.lastRun().updated()).as("补扫必须以 force 执行").isEqualTo(1);
    }

    @Test
    void syncStopsWhenSourcesLeaseIsTakenOverByAnotherLease() throws Exception {
        Files.writeString(notes.resolve("a.md"), "# A\n正文 A", StandardCharsets.UTF_8);
        Files.writeString(notes.resolve("b.md"), "# B\n正文 B", StandardCharsets.UTF_8);

        // 反射读取 sync 线程的现役租约：测试需要在 upsert 回调里模拟“被强制释放后接管”
        java.lang.reflect.Field currentField =
                IndexActivityGuard.class.getDeclaredField("current");
        currentField.setAccessible(true);
        @SuppressWarnings("unchecked")
        ThreadLocal<IndexActivityGuard.Lease> current =
                (ThreadLocal<IndexActivityGuard.Lease>) currentField.get(guard);
        java.util.concurrent.atomic.AtomicReference<IndexActivityGuard.Lease> replacement =
                new java.util.concurrent.atomic.AtomicReference<>();
        org.mockito.Mockito.doAnswer(invocation -> {
            IndexActivityGuard.Lease held = current.get();
            guard.release(held);
            Thread taker = new Thread(() -> replacement.set(
                    guard.tryAcquire(IndexActivityGuard.SOURCES).orElseThrow()));
            taker.start();
            taker.join();
            return new RagService.IngestResult(invocation.getArgument(0), 1, 0);
        }).when(ragService).upsert(anyString(), anyString(), anyMap());

        try {
            // 旧实现只比较 label：同名新租约接管后仍继续扫描；必须按租约身份停止
            assertThatThrownBy(() -> service.sync(false))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("索引活动锁已丢失");
        } finally {
            guard.release(replacement.get());
        }
    }

    @Test
    void lockContentionRetriesAtMostOnce() {
        ScheduledExecutorService scheduler = mock(ScheduledExecutorService.class);
        SourceSyncService retrying = new SourceSyncService(ragService,
                new DocumentArchive(objectMapper, properties), properties,
                new SourceStateStore(objectMapper, properties), guard, scheduler);
        IndexActivityGuard.Lease lease = guard.tryAcquire(IndexActivityGuard.SOURCES).orElseThrow();
        try {
            // 重试任务执行时重排的扫描直接在当前线程跑（仍然拿不到锁）
            org.mockito.Mockito.doAnswer(invocation -> {
                ((Runnable) invocation.getArgument(0)).run();
                return null;
            }).when(scheduler).execute(any(Runnable.class));

            assertThatThrownBy(() -> retrying.sync(false))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("其他索引任务正在执行");
            ArgumentCaptor<Runnable> retry = ArgumentCaptor.forClass(Runnable.class);
            verify(scheduler, times(1)).schedule(retry.capture(),
                    eq(SourceSyncService.RETRY_DELAY_SECONDS), eq(TimeUnit.SECONDS));

            // 执行那次重试：锁仍被占用，不得再排第二次（否则每 30 秒无限重排）
            retry.getValue().run();

            verify(scheduler, times(1)).schedule(any(Runnable.class),
                    org.mockito.ArgumentMatchers.anyLong(), eq(TimeUnit.SECONDS));
        } finally {
            guard.release(lease);
            retrying.shutdown();
        }
    }

    @Test
    void newAcceptedTriggerGetsFreshRetryBudget() {
        ScheduledExecutorService scheduler = mock(ScheduledExecutorService.class);
        SourceSyncService retrying = new SourceSyncService(ragService,
                new DocumentArchive(objectMapper, properties), properties,
                new SourceStateStore(objectMapper, properties), guard, scheduler);
        IndexActivityGuard.Lease lease = guard.tryAcquire(IndexActivityGuard.SOURCES).orElseThrow();
        try {
            // 调度任务先入队不执行：与生产异步调度一致，让 syncAsync 的预算复位先于扫描发生
            List<Runnable> queued = new java.util.ArrayList<>();
            org.mockito.Mockito.doAnswer(invocation -> {
                queued.add(invocation.getArgument(0));
                return null;
            }).when(scheduler).execute(any(Runnable.class));

            // 第一次手动触发：扫描取不到锁 → 排一次 30s 重试
            assertThat(retrying.syncAsync(false).accepted()).isTrue();
            queued.removeFirst().run();
            ArgumentCaptor<Runnable> retry = ArgumentCaptor.forClass(Runnable.class);
            verify(scheduler, times(1)).schedule(retry.capture(),
                    eq(SourceSyncService.RETRY_DELAY_SECONDS), eq(TimeUnit.SECONDS));

            // 执行重试：仍取不到锁，预算用尽，不得再排第二次
            retry.getValue().run();
            queued.removeFirst().run();
            verify(scheduler, times(1)).schedule(any(Runnable.class),
                    org.mockito.ArgumentMatchers.anyLong(), eq(TimeUnit.SECONDS));

            // 第二次手动触发是新受理，必须拥有新的重试预算：否则 accepted=true 却永远不会再执行
            assertThat(retrying.syncAsync(false).accepted()).isTrue();
            queued.removeFirst().run();
            verify(scheduler, times(2)).schedule(any(Runnable.class),
                    org.mockito.ArgumentMatchers.anyLong(), eq(TimeUnit.SECONDS));
        } finally {
            guard.release(lease);
            retrying.shutdown();
        }
    }

    @Test
    void successfulSyncCancelsQueuedRetry() {
        ScheduledExecutorService scheduler = mock(ScheduledExecutorService.class);
        java.util.concurrent.ScheduledFuture<?> retry =
                mock(java.util.concurrent.ScheduledFuture.class);
        org.mockito.Mockito.doReturn(retry)
                .when(scheduler).schedule(any(Runnable.class), anyLong(), eq(TimeUnit.SECONDS));
        SourceSyncService retrying = new SourceSyncService(ragService,
                new DocumentArchive(objectMapper, properties), properties,
                new SourceStateStore(objectMapper, properties), guard, scheduler);
        IndexActivityGuard.Lease lease = guard.tryAcquire(IndexActivityGuard.SOURCES).orElseThrow();
        try {
            assertThatThrownBy(() -> retrying.sync(false))
                    .isInstanceOf(IllegalStateException.class);
        } finally {
            guard.release(lease);
        }

        // 取锁失败排了一次 30s 重试；随后成功的一轮必须取消它，避免多跑一轮扫描
        retrying.sync(false);

        verify(retry).cancel(false);
        retrying.shutdown();
    }

    @Test
    void unchangedSyncDoesNotRewriteStateFile() throws Exception {
        write(notes, "a.md", "AAA");
        service.sync(false);
        SourceStateStore store =
                org.mockito.Mockito.spy(new SourceStateStore(objectMapper, properties));
        SourceSyncService quiet = new SourceSyncService(ragService,
                new DocumentArchive(objectMapper, properties), properties, store, guard);
        try {
            // F-10-9：本轮无任何状态变化，合并结果与磁盘最新一致，不得再做整份 fsync 重写
            quiet.sync(false);
        } finally {
            quiet.shutdown();
        }

        verify(store, never()).save(any());
    }

    @Test
    void tombstoneWrittenDuringSyncIsNotClobberedBySnapshotSave() throws Exception {
        write(notes, "a.md", "AAA");
        service.sync(false);
        String documentId = SourceSyncService.documentIdFor("notes", "a.md");
        SourceStateStore store =
                org.mockito.Mockito.spy(new SourceStateStore(objectMapper, properties));
        SourceStateStore.Snapshot initial = store.load();
        SourceStateStore.IgnoredFile concurrentTombstone = new SourceStateStore.IgnoredFile(
                documentId, "notes", notes.toString(), "a.md", 3, 1, "sha");
        SourceStateStore.Snapshot concurrent = new SourceStateStore.Snapshot(
                new SourceStateStore.State(Map.of(),
                        Map.of("notes::a.md", concurrentTombstone)), true);
        // 首读是扫描开始时的快照；保存前复查时并发 removeFromState 已写入墓碑
        when(store.load()).thenReturn(initial, concurrent);
        SourceSyncService racing = new SourceSyncService(ragService,
                new DocumentArchive(objectMapper, properties), properties, store, guard);
        try {
            // 本轮另有新文件导入：合并结果与磁盘最新状态不同，必须落盘。
            // （若本轮毫无变化，F-10-9 的“等价不重写”会跳过保存，本用例就失去判别对象）
            write(notes, "b.md", "BBB");
            racing.sync(false);
        } finally {
            racing.shutdown();
        }

        ArgumentCaptor<SourceStateStore.State> saved =
                ArgumentCaptor.forClass(SourceStateStore.State.class);
        verify(store).save(saved.capture());
        // 整轮扫描期间的墓碑不得被开始时的旧快照覆盖
        assertThat(saved.getValue().ignored()).containsKey("notes::a.md");
        assertThat(saved.getValue().files()).doesNotContainKey("notes::a.md");
        assertThat(saved.getValue().files()).containsKey("notes::b.md");
    }

    @Test
    void rejectedScheduleDoesNotUpdateLastTrigger() {
        ScheduledExecutorService rejecting = mock(ScheduledExecutorService.class);
        org.mockito.Mockito.doThrow(new java.util.concurrent.RejectedExecutionException())
                .when(rejecting).execute(any());
        SourceSyncService rejected = new SourceSyncService(ragService,
                new DocumentArchive(objectMapper, properties), properties,
                new SourceStateStore(objectMapper, properties), guard, rejecting);
        try {
            SourceSyncService.Accepted accepted = rejected.syncAsync(false);

            assertThat(accepted.accepted()).isFalse();
            // F-10-6：调度器关闭与“已在运行/排队”不得共用文案
            assertThat(accepted.message()).contains("调度器已关闭");
            // 调度失败时状态不得显示一个从未运行的触发
            assertThat(rejected.status().lastTrigger()).isNull();
        } finally {
            rejected.shutdown();
        }
    }

    @Test
    void blankedTombstonedFileRefreshesStampButKeepsSha() throws Exception {
        Path file = write(notes, "a.md", "AAA");
        service.sync(false);
        String documentId = SourceSyncService.documentIdFor("notes", "a.md");
        service.removeFromState(documentId);
        String originalSha = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                .digest("AAA".getBytes(StandardCharsets.UTF_8)));

        Files.writeString(file, "", StandardCharsets.UTF_8);
        Files.setLastModifiedTime(file, FileTime.fromMillis(
                Files.getLastModifiedTime(file).toMillis() + 2_000));
        service.sync(false);

        SourceStateStore.IgnoredFile tombstone =
                new SourceStateStore(objectMapper, properties).load().state()
                        .ignored().get("notes::a.md");
        assertThat(tombstone).isNotNull();
        // 保留 sha（恢复原内容仍不重导），但刷新时间戳让下一轮直接跳过
        assertThat(tombstone.sha256()).isEqualTo(originalSha);
        assertThat(tombstone.modifiedMillis())
                .isEqualTo(Files.getLastModifiedTime(file).toMillis());
        assertThat(service.sync(false).skipped()).isEqualTo(1);
    }

    @Test
    void watcherTriggersScanOnFileChanges() throws Exception {
        properties.getSources().setScanOnStartup(false);
        properties.getSources().setScanIntervalSeconds(0);
        properties.getSources().setWatchEnabled(true);
        properties.getSources().setWatchDebounceSeconds(1);
        service.onApplicationReady();

        write(notes, "a.md", "AAA");

        SourceSyncService.Status status = awaitLastRun(10);
        assertThat(status.lastRun().indexed()).isEqualTo(1);
        assertThat(status.lastTrigger()).isEqualTo("文件变化");
    }

    /** 等异步扫描产出指定 updated 数；慢 CI 上比固定 5 秒轮询上限更稳。 */
    private SourceSyncService.Status awaitUpdated(int expected, int seconds) throws InterruptedException {
        long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(seconds);
        SourceSyncService.Status status = service.status();
        while (System.nanoTime() < deadline
                && (status.lastRun() == null || status.lastRun().updated() != expected)) {
            Thread.sleep(50);
            status = service.status();
        }
        return status;
    }

    private SourceSyncService.Status awaitLastRun(int seconds) throws InterruptedException {
        long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(seconds);
        while (System.nanoTime() < deadline) {
            SourceSyncService.Status status = service.status();
            if (status.lastRun() != null) {
                return status;
            }
            Thread.sleep(50);
        }
        throw new AssertionError("目录导入未在 " + seconds + " 秒内完成");
    }

    private Path write(Path root, String relative, String content) throws IOException {
        Path file = root.resolve(relative);
        Files.createDirectories(file.getParent());
        Files.writeString(file, content, StandardCharsets.UTF_8);
        return file;
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static ArgumentCaptor<Map<String, String>> mapCaptor() {
        return (ArgumentCaptor) ArgumentCaptor.forClass(Map.class);
    }
}
