package com.smallrag.ragmcp.rag.sources;

import com.smallrag.ragmcp.config.RagProperties;
import lombok.extern.slf4j.Slf4j;

import java.io.IOException;
import java.nio.file.FileSystems;
import java.nio.file.FileVisitOption;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.PathMatcher;
import java.nio.file.Paths;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 源目录扫描：解析根目录配置、遍历文件树并应用隐藏 / 排除 / 扩展名过滤。
 *
 * <p>从 {@link SourceSyncService} 抽出，行为不变。只负责“发现候选文件”，
 * 不读写增量状态、不导入文档；watcher 复用这里的排除规则与隐藏判断。
 *
 * @author zjk
 */
@Slf4j
final class SourceScanner {

    private SourceScanner() {
    }

    /**
     * 一个已配置的源根目录。
     *
     * @param path 绝对路径
     * @param key  稳定 label（文档 id 命名空间）
     */
    record Root(Path path, String key) {
    }

    /**
     * 一个待导入的源文件。
     *
     * @param rootKey  源根 label
     * @param rootPath 源根绝对路径
     * @param path     文件绝对路径
     * @param file     相对源根的路径（使用 {@code /}）
     * @param key      {@code root::file}
     */
    record Candidate(String rootKey, String rootPath, Path path, String file, String key) {
    }

    /**
     * 一轮扫描的发现结果。
     *
     * @param candidates   候选文件（按 key 排序）
     * @param partialRoots 本轮扫描不完整的根目录（禁用删除检测）
     * @param scannedRoots 本轮成功访问的根目录
     * @param seenKeys     归属候选的 {@code root::file}（物理文件去重后，供删除检测）
     * @param rootEntries  每个成功扫描根目录访问到的目录项数（不含根自身；0 表示空目录）
     */
    record ScanResult(List<Candidate> candidates, Set<String> partialRoots,
            Set<String> scannedRoots, Set<String> seenKeys, Map<String, Integer> rootEntries) {
    }

    /**
     * 解析 {@code rag.sources.directories} 配置；label 重复或根目录重复 / 嵌套时抛出异常。
     *
     * <p>路径按扫描同一口径比较（{@code toRealPath()}，失败回退绝对规范化路径）：
     * 两个 label 指向同一物理目录时，后一个根的文件全部被前一个根遮蔽，
     * {@code seenKeys} 恒为空，{@code delete-missing} 会把它的文档当成“源文件已删除”；
     * 嵌套根同理（内层根完全落在外层根内）。拒绝后同步失败并写入 {@code lastError}，
     * 已有文档与状态保持不变。
     *
     * @param sources 源目录配置
     * @return 源根目录列表
     */
    static List<Root> resolveRoots(RagProperties.Sources sources) {
        Map<String, Root> roots = new LinkedHashMap<>();
        // 已配置根的真实路径 → 根：用于拒绝同一物理目录或嵌套目录
        Map<Path, Root> resolvedPaths = new LinkedHashMap<>();
        for (String entry : sources.directoryList()) {
            String label = null;
            String raw = entry;
            int equals = entry.indexOf('=');
            if (equals > 0
                    && !entry.substring(0, equals).contains("/")
                    && !entry.substring(0, equals).contains("\\")) {
                label = entry.substring(0, equals).trim();
                raw = entry.substring(equals + 1).trim();
            }
            if (raw.isBlank()) {
                continue;
            }
            Path path = Paths.get(raw).toAbsolutePath().normalize();
            String key = label != null && !label.isBlank() ? label : defaultLabel(path);
            if (roots.containsKey(key)) {
                throw new IllegalStateException("源目录 label 重复: " + key
                        + "，请用 label=/absolute/path 显式命名");
            }
            Path realPath = realPathOrNormalized(path);
            for (Map.Entry<Path, Root> existing : resolvedPaths.entrySet()) {
                Path other = existing.getKey();
                if (realPath.equals(other) || realPath.startsWith(other)
                        || other.startsWith(realPath)) {
                    Root owner = existing.getValue();
                    throw new IllegalStateException("源目录重复或嵌套: label=" + key
                            + " path=" + path + " 与 label=" + owner.key() + " path=" + owner.path()
                            + "（真实路径=" + realPath + "）；"
                            + "同一目录或嵌套目录会让后一个 label 的文档被 delete-missing 误删，"
                            + "请为每个 label 配置独立目录");
                }
            }
            Root root = new Root(path, key);
            resolvedPaths.put(realPath, root);
            roots.put(key, root);
        }
        return List.copyOf(roots.values());
    }

    /**
     * 根目录用于重复判定时的路径：存在则取真实路径（链接与目标同判），
     * 不存在 / 不可访问时回退绝对规范化路径（扫描本身会跳过不存在的根）。
     *
     * @param path 配置的绝对规范化路径
     * @return 用于比较的路径
     */
    private static Path realPathOrNormalized(Path path) {
        try {
            return path.toRealPath();
        } catch (IOException e) {
            return path.toAbsolutePath().normalize();
        }
    }

    static String defaultLabel(Path path) {
        Path name = path.getFileName();
        return name == null ? path.toString() : name.toString();
    }

    /**
     * 解析用于遍历 / watcher 注册的根目录真实路径：链接根按目标目录处理，
     * {@code follow-symlinks} 只约束根内条目。
     *
     * @param root 源根目录
     * @return 真实路径；根不存在、不是目录或无法解析（坏链接）时为 {@code null}
     */
    static Path resolveRealRoot(Root root) {
        if (!Files.isDirectory(root.path())) {
            log.warn("源目录不存在或不是目录，跳过: {} (label={})", root.path(), root.key());
            return null;
        }
        try {
            return root.path().toRealPath();
        } catch (IOException e) {
            log.warn("源目录无法解析真实路径，跳过: {} (label={}) ({})",
                    root.path(), root.key(), e.toString());
            return null;
        }
    }

    /**
     * 扫描全部源根目录，收集候选文件与删除检测所需的根目录信息。
     *
     * <p>信任边界（F-10-7）：{@code follow-symlinks=true} 时只做物理路径去重，
     * 不校验解析后的真实路径仍在源根之下——根内指向 {@code /etc}、{@code /home} 等
     * 外部位置的链接目录/文件会被遍历，匹配扩展名且可读的内容会进入知识库。
     * 默认 {@code false}；开启即表示信任源目录内的链接，不是沙箱隔离。
     *
     * @param roots   源根目录
     * @param sources 源目录配置
     * @return 本轮发现结果
     */
    static ScanResult scan(List<Root> roots, RagProperties.Sources sources) {
        List<Candidate> candidates = new ArrayList<>();
        Set<Path> seenPaths = new HashSet<>();
        Set<String> seenKeys = new HashSet<>();
        Set<String> scannedRoots = new HashSet<>();
        Set<String> partialRoots = new HashSet<>();
        Map<String, Integer> rootEntries = new LinkedHashMap<>();
        for (Root root : roots) {
            Path scanRoot = resolveRealRoot(root);
            if (scanRoot == null) {
                continue;
            }
            // 状态键仍是配置的根路径：换成真实路径会让既有状态全部看起来“已消失”
            String rootPath = root.path().toString();
            scannedRoots.add(rootPath);
            walk(root, scanRoot, sources, candidates, seenPaths, seenKeys, partialRoots,
                    rootEntries);
        }
        candidates.sort(Comparator.comparing(Candidate::key));
        return new ScanResult(List.copyOf(candidates), Set.copyOf(partialRoots),
                Set.copyOf(scannedRoots), Set.copyOf(seenKeys), Map.copyOf(rootEntries));
    }

    private static void walk(Root root, Path scanRoot, RagProperties.Sources sources,
            List<Candidate> candidates, Set<Path> seenPaths, Set<String> seenKeys,
            Set<String> partialRoots, Map<String, Integer> rootEntries) {
        Set<FileVisitOption> options = sources.isFollowSymlinks()
                ? EnumSet.of(FileVisitOption.FOLLOW_LINKS)
                : EnumSet.noneOf(FileVisitOption.class);
        Set<PathMatcher> excludes = compileExcludes(sources.excludeList());
        Set<String> extensions = new HashSet<>(sources.extensionList());
        String rootPath = root.path().toString();

        try {
            // 从解析后的真实根遍历：链接根按目标目录处理，follow-symlinks 只约束根内条目
            Files.walkFileTree(scanRoot, options, Integer.MAX_VALUE, new SimpleFileVisitor<>() {
                @Override
                public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attributes) {
                    if (!dir.equals(scanRoot)) {
                        // 目录项计数先于隐藏/排除过滤：只要根里有东西就不算“空根”
                        rootEntries.merge(rootPath, 1, Integer::sum);
                        if (sources.isSkipHidden() && isHidden(dir)) {
                            return FileVisitResult.SKIP_SUBTREE;
                        }
                        if (isExcluded(scanRoot.relativize(dir), true, excludes)) {
                            return FileVisitResult.SKIP_SUBTREE;
                        }
                    }
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFile(Path path, BasicFileAttributes attributes) {
                    rootEntries.merge(rootPath, 1, Integer::sum);
                    if (!attributes.isRegularFile()) {
                        return FileVisitResult.CONTINUE;
                    }
                    if (sources.isSkipHidden() && isHidden(path)) {
                        return FileVisitResult.CONTINUE;
                    }
                    Path relative = scanRoot.relativize(path);
                    if (!matchesExtension(relative, extensions)
                            || isExcluded(relative, false, excludes)) {
                        return FileVisitResult.CONTINUE;
                    }
                    String file = toPosix(relative);
                    String key = key(root.key(), file);
                    Path absolute = path.toAbsolutePath().normalize();
                    try {
                        // follow-symlinks 下同一物理文件可能经真实路径与链接路径各出现一次：
                        // 解析真实路径去重，避免同一内容入两份向量/归档
                        absolute = path.toRealPath();
                    } catch (IOException e) {
                        // 文件不可访问时保留规范化绝对路径（后续读取会失败并记入 partial root）
                    }
                    if (!seenPaths.add(absolute)) {
                        // 物理文件已归属更早的根/路径：不登记 key，否则被遮蔽根的陈旧状态
                        // 会因“文件仍在”永远躲过 delete-missing
                        return FileVisitResult.CONTINUE;
                    }
                    seenKeys.add(key);
                    candidates.add(new Candidate(
                            root.key(), rootPath, absolute, file, key));
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFileFailed(Path path, IOException e) {
                    log.warn("访问源路径失败，本轮禁用该根目录的删除检测: {} ({})",
                            path, e.toString());
                    partialRoots.add(rootPath);
                    return FileVisitResult.CONTINUE;
                }
            });
        } catch (IOException e) {
            partialRoots.add(rootPath);
            log.warn("扫描源目录失败，本轮禁用该根目录的删除检测: {} ({})",
                    root.path(), e.toString());
        }
    }

    static String key(String rootKey, String file) {
        return rootKey + "::" + file;
    }

    static Set<PathMatcher> compileExcludes(List<String> patterns) {
        Set<PathMatcher> matchers = new HashSet<>();
        for (String pattern : patterns) {
            try {
                matchers.add(FileSystems.getDefault().getPathMatcher("glob:" + pattern));
            } catch (RuntimeException e) {
                log.warn("忽略非法的目录导入排除规则: {} ({})", pattern, e.toString());
            }
        }
        return matchers;
    }

    static boolean isExcluded(Path relative, boolean directory, Set<PathMatcher> matchers) {
        String file = toPosix(relative);
        Path path = Path.of(file);
        // 以 / 开头的形式让 "**/name/**" 也能匹配顶层 name/
        Path rooted = Path.of("/" + file);
        for (PathMatcher matcher : matchers) {
            if (matcher.matches(path) || matcher.matches(rooted)) {
                return true;
            }
            if (directory && (matcher.matches(path.resolve("__dir__"))
                    || matcher.matches(rooted.resolve("__dir__")))) {
                return true;
            }
        }
        return false;
    }

    private static boolean matchesExtension(Path relative, Set<String> extensions) {
        String name = relative.getFileName().toString().toLowerCase(Locale.ROOT);
        return extensions.stream().anyMatch(name::endsWith);
    }

    static boolean isHidden(Path path) {
        Path name = path.getFileName();
        return name != null && name.toString().startsWith(".");
    }

    private static String toPosix(Path path) {
        return path.toString().replace('\\', '/');
    }
}
