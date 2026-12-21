package com.smallrag.ragmcp.rag.sources;

import com.smallrag.ragmcp.config.RagProperties;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.ObjectMapper;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@link SourceStateStore} 的读写、旧格式兼容与损坏降级测试。
 *
 * @author zjk
 */
class SourceStateStoreTest {

    @TempDir
    Path tempDir;

    private Path stateFile;
    private SourceStateStore store;

    @BeforeEach
    void setUp() {
        RagProperties properties = new RagProperties();
        stateFile = tempDir.resolve("state.json");
        properties.getSources().setStateFile(stateFile.toString());
        store = new SourceStateStore(new ObjectMapper(), properties);
    }

    @Test
    void missingStateFileIsReportedAsAbsent() {
        SourceStateStore.Snapshot snapshot = store.load();

        assertThat(snapshot.present()).isFalse();
        assertThat(snapshot.state().files()).isEmpty();
        assertThat(snapshot.state().ignored()).isEmpty();
    }

    @Test
    void saveAndLoadRoundTripFilesAndTombstones() {
        SourceStateStore.FileState file = new SourceStateStore.FileState(
                "doc-1", "notes", "/data/sources/notes", "a.md", 3, 1000, "sha-a", "now");
        SourceStateStore.IgnoredFile ignored = new SourceStateStore.IgnoredFile(
                "doc-2", "notes", "/data/sources/notes", "b.md", 5, 2000, "sha-b");
        SourceStateStore.State state = new SourceStateStore.State(
                Map.of("notes::a.md", file), Map.of("notes::b.md", ignored));

        store.save(state);
        SourceStateStore.Snapshot snapshot = store.load();

        assertThat(snapshot.present()).isTrue();
        assertThat(snapshot.state().files()).containsEntry("notes::a.md", file);
        assertThat(snapshot.state().ignored()).containsEntry("notes::b.md", ignored);
    }

    @Test
    void legacyStateWithoutRootPathIsMigratedToLabelPlusAbsolutePath() throws Exception {
        // v0.0.4 之前 root 存的是绝对路径，且没有 rootPath 字段
        Files.writeString(stateFile, """
                {"files":{"notes::a.md":{"documentId":"doc-1",
                  "root":"/data/sources/notes","file":"a.md","size":1,
                  "modifiedMillis":2,"sha256":"sha","indexedAt":"now"}},
                 "ignored":{}}
                """);

        SourceStateStore.Snapshot snapshot = store.load();

        assertThat(snapshot.present()).isTrue();
        SourceStateStore.FileState file = snapshot.state().files().get("notes::a.md");
        assertThat(file.root()).isEqualTo("notes");
        assertThat(file.rootPath()).isEqualTo("/data/sources/notes");
    }

    @Test
    void legacyIgnoredEntryWithoutRootPathIsMigratedLikeFileState() throws Exception {
        // FileState 已迁移，墓碑条目同样需要：否则 rootPath 为 null 使根保护与墓碑清理全部失效
        Files.writeString(stateFile, """
                {"files":{},
                 "ignored":{"notes::b.md":{"documentId":"doc-2",
                  "root":"/data/sources/notes","file":"b.md","size":1,
                  "modifiedMillis":2,"sha256":"sha"}}}
                """);

        SourceStateStore.Snapshot snapshot = store.load();

        SourceStateStore.IgnoredFile ignored = snapshot.state().ignored().get("notes::b.md");
        assertThat(ignored.root()).isEqualTo("notes");
        assertThat(ignored.rootPath()).isEqualTo("/data/sources/notes");
    }

    @Test
    void corruptStateFileDegradesToAbsentInsteadOfThrowing() throws Exception {
        Files.writeString(stateFile, "{corrupt");

        SourceStateStore.Snapshot snapshot = store.load();

        // 损坏按缺失处理：调用方从归档重建，最坏多一次幂等重索引
        assertThat(snapshot.present()).isFalse();
        assertThat(snapshot.state().files()).isEmpty();
    }

    @Test
    void saveLeavesNoTemporaryFilesBehind() throws Exception {
        store.save(SourceStateStore.State.empty());

        try (Stream<Path> entries = Files.list(tempDir)) {
            assertThat(entries.map(path -> path.getFileName().toString()))
                    .containsExactly("state.json");
        }
    }
}
