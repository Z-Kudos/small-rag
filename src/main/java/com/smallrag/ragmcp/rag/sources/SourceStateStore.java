package com.smallrag.ragmcp.rag.sources;

import com.smallrag.ragmcp.config.RagProperties;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 目录导入的增量状态：记录每个源文件的指纹与对应文档 id。
 *
 * <p>状态文件默认位于 {@code <archive-dir>/.sources/state.json}，与归档同卷；
 * 使用“临时文件 + fsync + 原子替换 + 目录 fsync”写入，保证掉电后仍能读到完整状态。
 * 文件丢失或损坏时 {@link #load()} 返回 {@code present=false}，由
 * {@code SourceSyncService.loadState()} 决定是否从归档元数据重建。
 *
 * @author zjk
 */
@Component
@Slf4j
public class SourceStateStore {

    /**
     * 单个源文件的已导入状态。
     *
     * @param documentId     文档 id
     * @param root           源根目录的稳定标识（label；默认取目录名）
     * @param rootPath       源根目录的绝对路径（用于删除检测）
     * @param file           相对源根目录的文件路径（使用 {@code /}）
     * @param size           文件字节数
     * @param modifiedMillis 文件 mtime（毫秒）
     * @param sha256         文件内容 SHA-256（十六进制）
     * @param indexedAt      最近一次状态刷新时间（ISO-8601；正常导入为导入时间，
     *                       从归档重建时取归档 updatedAt）
     */
    public record FileState(
            String documentId,
            String root,
            String rootPath,
            String file,
            long size,
            long modifiedMillis,
            String sha256,
            String indexedAt) {

        /**
         * 兼容旧版状态：旧字段 {@code root} 存的是绝对路径，没有 {@code rootPath}。
         */
        public FileState {
            RootFields migrated = migrateLegacyRoot(root, rootPath);
            root = migrated.root();
            rootPath = migrated.rootPath();
        }
    }

    /**
     * 手动删除后的“墓碑”：源文件内容未变时不再自动重新导入。
     *
     * @param documentId     原文档 id
     * @param root           源根目录标识
     * @param rootPath       源根目录绝对路径
     * @param file           相对文件路径
     * @param size           删除时文件字节数
     * @param modifiedMillis 删除时文件 mtime（毫秒）
     * @param sha256         删除时文件内容 SHA-256
     */
    public record IgnoredFile(
            String documentId,
            String root,
            String rootPath,
            String file,
            long size,
            long modifiedMillis,
            String sha256) {

        /**
         * 与 {@link FileState} 相同的旧格式迁移：否则 rootPath 为 null 会让根保护与墓碑清理失效。
         */
        public IgnoredFile {
            RootFields migrated = migrateLegacyRoot(root, rootPath);
            root = migrated.root();
            rootPath = migrated.rootPath();
        }
    }

    /**
     * 旧版状态里 {@code root} 是绝对路径且没有 {@code rootPath}：拆成 label + 绝对路径。
     *
     * @param root     源根标识（旧格式为绝对路径）
     * @param rootPath 源根绝对路径
     * @return 迁移后的两个字段
     */
    private static RootFields migrateLegacyRoot(String root, String rootPath) {
        if ((rootPath == null || rootPath.isBlank()) && root != null && !root.isBlank()) {
            Path name = Path.of(root).getFileName();
            return new RootFields(name == null ? root : name.toString(), root);
        }
        return new RootFields(root, rootPath);
    }

    /**
     * 迁移后的源根字段。
     *
     * @param root     源根标识
     * @param rootPath 源根绝对路径
     */
    private record RootFields(String root, String rootPath) {
    }

    /**
     * 全部源文件状态；key 为 {@code root::file}。
     *
     * @param files   已导入的源文件
     * @param ignored 手动删除、等待源文件变化的墓碑
     */
    public record State(Map<String, FileState> files, Map<String, IgnoredFile> ignored) {

        public State {
            // F-10-9：保序包装而非 Map.copyOf（后者丢弃插入顺序，状态文件键序随内容哈希变化）。
            // 只读视图语义不变，只是落盘与跨重启 diff 稳定。
            files = files == null
                    ? Map.of()
                    : Collections.unmodifiableMap(new LinkedHashMap<>(files));
            ignored = ignored == null
                    ? Map.of()
                    : Collections.unmodifiableMap(new LinkedHashMap<>(ignored));
        }

        public State(Map<String, FileState> files) {
            this(files, Map.of());
        }

        public static State empty() {
            return new State(Map.of(), Map.of());
        }
    }

    /**
     * 读取结果：区分“文件不存在（需要从归档重建）”与“存在但为空”。
     *
     * @param state   状态
     * @param present 状态文件是否存在且可读
     */
    public record Snapshot(State state, boolean present) {
    }

    private final ObjectMapper objectMapper;
    private final Path path;

    /**
     * @param objectMapper JSON 序列化
     * @param properties   目录导入配置（状态文件路径默认在归档目录下）
     */
    public SourceStateStore(ObjectMapper objectMapper, RagProperties properties) {
        this.objectMapper = objectMapper;
        this.path = resolvePath(properties);
    }

    /**
     * @return 状态文件路径
     */
    public Path path() {
        return path;
    }

    /**
     * 读取状态；文件不存在或损坏时返回 {@code present=false}。
     *
     * @return 状态快照
     */
    public synchronized Snapshot load() {
        if (!Files.isRegularFile(path)) {
            return new Snapshot(State.empty(), false);
        }
        try {
            State state = objectMapper.readValue(path, State.class);
            if (state == null) {
                return new Snapshot(State.empty(), false);
            }
            return new Snapshot(state, true);
        } catch (Exception e) {
            log.warn("读取目录导入状态失败，将从归档重建: {} ({})", path, e.toString());
            return new Snapshot(State.empty(), false);
        }
    }

    /**
     * 原子写入状态；失败抛运行时异常。
     *
     * @param state 状态
     */
    public synchronized void save(State state) {
        Path temporary = null;
        try {
            Files.createDirectories(path.getParent());
            temporary = Files.createTempFile(path.getParent(), "sources-state", ".tmp");
            objectMapper.writeValue(temporary, state);
            // 原子替换只保证命名原子性，不保证数据已落盘：先 fsync 临时文件
            try (FileChannel channel = FileChannel.open(temporary, StandardOpenOption.WRITE)) {
                channel.force(true);
            }
            try {
                Files.move(temporary, path,
                        StandardCopyOption.REPLACE_EXISTING,
                        StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(temporary, path, StandardCopyOption.REPLACE_EXISTING);
            }
            // rename 本身的持久化需要同步父目录（Windows 等不支持目录通道时只降级为 debug）
            forceDirectory(path.getParent());
        } catch (Exception e) {
            throw new IllegalStateException("写入目录导入状态失败: " + path, e);
        } finally {
            if (temporary != null) {
                try {
                    Files.deleteIfExists(temporary);
                } catch (IOException e) {
                    log.debug("清理目录导入状态临时文件失败: {}", temporary, e);
                }
            }
        }
    }

    /**
     * 同步目录项（rename 的持久化）；平台不支持打开目录时只记 debug。
     *
     * @param directory 目录，可为 null
     */
    private static void forceDirectory(Path directory) {
        if (directory == null) {
            return;
        }
        try (FileChannel channel = FileChannel.open(directory, StandardOpenOption.READ)) {
            channel.force(true);
        } catch (IOException e) {
            log.debug("同步状态文件目录失败: {} ({})", directory, e.toString());
        }
    }

    private static Path resolvePath(RagProperties properties) {
        String configured = properties.getSources().getStateFile();
        if (configured != null && !configured.isBlank()) {
            return Paths.get(configured.trim()).toAbsolutePath().normalize();
        }
        return Paths.get(properties.getArchiveDir())
                .toAbsolutePath()
                .normalize()
                .resolve(".sources")
                .resolve("state.json");
    }
}
