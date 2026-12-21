package com.smallrag.ragmcp.rag.sources;

import com.smallrag.ragmcp.config.RagProperties;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * @author zjk
 */
class SourceScannerTest {

    @TempDir
    Path tempDir;

    @Test
    void appliesHiddenExcludeAndExtensionFilters() throws Exception {
        Path root = Files.createDirectories(tempDir.resolve("notes"));
        write(root, "a.md", "A");
        write(root, "b.txt", "B");
        write(root, "sub/c.markdown", "C");
        write(root, "drafts/d.md", "D");
        write(root, "node_modules/e.md", "E");
        write(root, ".hidden/f.md", "F");

        RagProperties.Sources sources = new RagProperties.Sources();
        sources.setDirectories(root.toString());
        sources.setExclude("drafts/**,**/node_modules/**");

        SourceScanner.ScanResult result = SourceScanner.scan(
                SourceScanner.resolveRoots(sources), sources);

        assertThat(result.candidates()).extracting(SourceScanner.Candidate::file)
                .containsExactly("a.md", "sub/c.markdown");
        assertThat(result.scannedRoots()).containsExactly(root.toString());
        assertThat(result.partialRoots()).isEmpty();
    }

    @Test
    void reportsPartialRootWhenTraversalFails() throws Exception {
        Path root = Files.createDirectories(tempDir.resolve("notes"));
        Path sub = Files.createDirectories(root.resolve("sub"));
        // 符号链接环：FOLLOW_LINKS 下触发 FileSystemLoopException → visitFileFailed
        try {
            Files.createSymbolicLink(sub.resolve("loop"), root);
        } catch (UnsupportedOperationException | IOException e) {
            Assumptions.assumeTrue(false, "平台不支持符号链接: " + e);
        }

        RagProperties.Sources sources = new RagProperties.Sources();
        sources.setDirectories(root.toString());
        sources.setFollowSymlinks(true);

        SourceScanner.ScanResult result = SourceScanner.scan(
                SourceScanner.resolveRoots(sources), sources);

        assertThat(result.partialRoots()).contains(root.toString());
        assertThat(result.scannedRoots()).contains(root.toString());
    }

    @Test
    void resolvesLabeledRootsAndRejectsDuplicateLabels() {
        RagProperties.Sources sources = new RagProperties.Sources();
        sources.setDirectories("kb=" + tempDir.resolve("a") + ",other=" + tempDir.resolve("b"));

        assertThat(SourceScanner.resolveRoots(sources))
                .extracting(SourceScanner.Root::key)
                .containsExactly("kb", "other");

        sources.setDirectories("dup=" + tempDir.resolve("a") + ",dup=" + tempDir.resolve("b"));
        assertThatThrownBy(() -> SourceScanner.resolveRoots(sources))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("label 重复");
    }

    @Test
    void relativePathWithEqualsKeepsDocumentedLabelSemantics() {
        RagProperties.Sources sources = new RagProperties.Sources();
        sources.setDirectories("docs=2024/notes");

        List<SourceScanner.Root> roots = SourceScanner.resolveRoots(sources);

        // 含 '=' 的相对路径按 label=path 解析（文档要求写成 ./ 或绝对路径来指代目录本身）
        assertThat(roots).extracting(SourceScanner.Root::key).containsExactly("docs");
        assertThat(roots.getFirst().path().toString()).endsWith("2024/notes");
    }

    @Test
    void rejectsTwoLabelsResolvingToTheSameDirectory() throws Exception {
        Path root = Files.createDirectories(tempDir.resolve("notes"));
        write(root, "a.md", "A");
        RagProperties.Sources sources = new RagProperties.Sources();
        // 两个 label 指向同一物理目录：第二个 label 的 seenKeys 恒为空，
        // delete-missing 会把它已索引的文档当作“源文件已删除”静默删除
        sources.setDirectories("first=" + root + ",second=" + root);

        assertThatThrownBy(() -> SourceScanner.resolveRoots(sources))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("重复或嵌套")
                .hasMessageContaining("first")
                .hasMessageContaining("second");
    }

    @Test
    void rejectsNestedRoots() throws Exception {
        Path root = Files.createDirectories(tempDir.resolve("notes"));
        Path sub = Files.createDirectories(root.resolve("sub"));
        RagProperties.Sources sources = new RagProperties.Sources();
        // 嵌套根同样被外层根完全遮蔽：内层 label 的文件永远归属外层
        sources.setDirectories("parent=" + root + ",child=" + sub);

        assertThatThrownBy(() -> SourceScanner.resolveRoots(sources))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("重复或嵌套")
                .hasMessageContaining("parent")
                .hasMessageContaining("child");
    }

    @Test
    void rejectsRootsAliasingThroughSymlink() throws Exception {
        Path real = Files.createDirectories(tempDir.resolve("real-notes"));
        Path link = tempDir.resolve("notes-link");
        try {
            Files.createSymbolicLink(link, real);
        } catch (UnsupportedOperationException | IOException e) {
            Assumptions.assumeTrue(false, "平台不支持符号链接: " + e);
        }
        RagProperties.Sources sources = new RagProperties.Sources();
        sources.setDirectories("real=" + real + ",link=" + link);

        // 路径字符串不同但解析到同一物理目录：按扫描同一口径（toRealPath）判定
        assertThatThrownBy(() -> SourceScanner.resolveRoots(sources))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("重复或嵌套")
                .hasMessageContaining("real")
                .hasMessageContaining("link");
    }

    @Test
    void symlinkedRootIsScannedThroughToItsTarget() throws Exception {
        Path real = Files.createDirectories(tempDir.resolve("real-notes"));
        write(real, "a.md", "A");
        write(real, "sub/b.md", "B");
        Path link = tempDir.resolve("notes-link");
        try {
            Files.createSymbolicLink(link, real);
        } catch (UnsupportedOperationException | IOException e) {
            Assumptions.assumeTrue(false, "平台不支持符号链接: " + e);
        }

        RagProperties.Sources sources = new RagProperties.Sources();
        sources.setDirectories(link.toString());

        SourceScanner.ScanResult result = SourceScanner.scan(
                SourceScanner.resolveRoots(sources), sources);

        // follow-symlinks=false 只约束根内条目：根链接本身按其目标目录扫描
        assertThat(result.candidates()).extracting(SourceScanner.Candidate::file)
                .containsExactly("a.md", "sub/b.md");
        // 状态键保持配置的根路径：换成真实路径会让既有状态全部看起来“已消失”
        assertThat(result.candidates()).extracting(SourceScanner.Candidate::rootPath)
                .containsOnly(link.toString());
        assertThat(result.scannedRoots()).containsExactly(link.toString());
        assertThat(result.partialRoots()).isEmpty();
    }

    @Test
    void brokenSymlinkRootIsSkipped() throws Exception {
        Path link = tempDir.resolve("broken-link");
        try {
            Files.createSymbolicLink(link, tempDir.resolve("missing"));
        } catch (UnsupportedOperationException | IOException e) {
            Assumptions.assumeTrue(false, "平台不支持符号链接: " + e);
        }
        RagProperties.Sources sources = new RagProperties.Sources();
        sources.setDirectories(link.toString());

        SourceScanner.ScanResult result = SourceScanner.scan(
                SourceScanner.resolveRoots(sources), sources);

        assertThat(result.candidates()).isEmpty();
        // 未成功访问的根不得进入 delete-missing 的删除判定
        assertThat(result.scannedRoots()).isEmpty();
        assertThat(result.partialRoots()).isEmpty();
    }

    @Test
    void followSymlinksDoesNotImportSamePhysicalFileTwice() throws Exception {
        Path root = Files.createDirectories(tempDir.resolve("notes"));
        write(root, "a.md", "A");
        try {
            Files.createSymbolicLink(root.resolve("link.md"), root.resolve("a.md"));
        } catch (UnsupportedOperationException | IOException e) {
            Assumptions.assumeTrue(false, "平台不支持符号链接: " + e);
        }

        RagProperties.Sources sources = new RagProperties.Sources();
        sources.setDirectories(root.toString());
        sources.setFollowSymlinks(true);

        SourceScanner.ScanResult result = SourceScanner.scan(
                SourceScanner.resolveRoots(sources), sources);

        // 区分度：不解析真实路径时同一物理文件会以 a.md / link.md 两个候选各入一份
        assertThat(result.candidates()).hasSize(1);
    }

    private static void write(Path root, String relative, String content) throws IOException {
        Path file = root.resolve(relative);
        Files.createDirectories(file.getParent());
        Files.writeString(file, content, StandardCharsets.UTF_8);
    }
}
