package com.smallrag.ragmcp.rag.archive;

import lombok.extern.slf4j.Slf4j;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * 归档摘要索引（{@code .archive/index.json}）的内存缓存与批量落盘策略。
 *
 * <p>索引只是加速读的缓存：{@link #ensureLoaded} 在索引缺失、版本不符或文件指纹
 * （size+mtimeNanos）不一致时从原文文件重建；写操作只更新内存摘要并标记脏，每
 * {@value #FLUSH_INTERVAL} 次写操作或显式 {@link #flush()} 时批量落盘，
 * 避免批量导入 / 重建时每篇文档都全量重写索引（O(N²) 写放大）。
 * 进程在落盘前崩溃也是安全的：下次启动按指纹发现索引陈旧后重建，不丢数据。
 *
 * <p>从 {@link DocumentArchive} 抽出，行为不变。落盘动作由拥有者注入：
 * {@code DocumentArchive} 传入自己的 {@code persistIndex()}，既保留归档禁用时的
 * 降级判断，也保留测试子类的计数接缝；测试可直接子类化并覆盖 {@link #persist()}。
 *
 * <p>非线程安全：由 {@code DocumentArchive} 的监视器串行化访问。
 *
 * @author zjk
 */
@Slf4j
class ArchiveSummaryIndex {

    private static final int INDEX_VERSION = 1;
    private static final String INDEX_DIRECTORY = ".archive";
    private static final String INDEX_FILE = "index.json";

    /**
     * 摘要索引批量落盘间隔：每 N 次写操作强制落盘一次。
     *
     * <p>批量导入 / 重建通常是数百到数千次写，逐次落盘是 O(N²) 的全量 JSON 重写；
     * 保留一个有限的落盘间隔即可限制崩溃时的丢失窗口，索引本身可从原文重建。
     */
    static final int FLUSH_INTERVAL = 20;

    private final ObjectMapper objectMapper;
    private final Path archiveDirectory;
    private final Path indexFile;
    private final BooleanSupplier persistAction;
    private final Map<String, ArchivedDocumentSummary> summaries = new LinkedHashMap<>();
    private final Map<String, String> fingerprints = new LinkedHashMap<>();
    private boolean loaded;
    private boolean loading;
    private boolean dirty;
    private int writesSinceFlush;

    /**
     * 使用自身 {@link #persist()} 作为落盘动作（测试与独立使用）。
     *
     * @param objectMapper JSON 序列化
     * @param archiveDirectory 归档目录（索引位于其下 {@code .archive/index.json}）
     */
    ArchiveSummaryIndex(ObjectMapper objectMapper, Path archiveDirectory) {
        this(objectMapper, archiveDirectory, null);
    }

    /**
     * @param objectMapper JSON 序列化
     * @param archiveDirectory 归档目录（索引位于其下 {@code .archive/index.json}）
     * @param persistAction 落盘动作；null 表示使用自身 {@link #persist()}
     */
    ArchiveSummaryIndex(ObjectMapper objectMapper, Path archiveDirectory,
            BooleanSupplier persistAction) {
        this.objectMapper = objectMapper;
        this.archiveDirectory = archiveDirectory;
        this.indexFile = archiveDirectory.resolve(INDEX_DIRECTORY).resolve(INDEX_FILE);
        this.persistAction = persistAction != null ? persistAction : this::persist;
    }

    /**
     * 确保摘要索引已加载：索引缺失、版本不符或文件指纹不一致时从原文重建。
     *
     * <p>已加载时直接返回，甚至不会调用 {@code files}：目录枚举只在确实需要
     * 加载 / 校验索引时发生，避免批量写路径每次都 O(N) 重列归档目录。
     *
     * @param files  归档文档文件供应者（UUID 文件名 + {@code .json}）；仅在未加载时调用
     * @param reader 读取原文；损坏 / 不完整的文档返回 null（跳过）
     * @throws IllegalStateException {@code files} 枚举失败，或 {@code reader} 读取原文发生 IO 失败；
     *                               此时 {@code loaded} 保持 false，下一次调用重试
     */
    void ensureLoaded(Supplier<List<Path>> files, Function<Path, ArchivedDocument> reader) {
        if (loaded) {
            return;
        }
        if (loading) {
            // 加载过程中的递归调用（例如自定义 persistAction 再次触发 ensureLoaded）：
            // 本次不重复加载；loaded 只在最外层成功后置位，失败后下一次调用仍会重试
            return;
        }
        loading = true;
        try {
            IndexFile persisted = loadIndexFile();
            List<Path> documentFiles = files.get();
            // 指纹（size+mtime）不一致也必须重建：同 id 文件外部替换时 id 集合不变，
            // 仅靠 id 集合会沿用陈旧摘要（驱动 TTL 误判/漏重切）
            Map<String, String> actualFingerprints = fingerprintsOf(documentFiles);
            if (documentFiles.isEmpty() && !summaries.isEmpty()) {
                // 0 文件 + 内存摘要非空：归档卷暂时不可见（空挂载点）远比真实全删更可能。
                // 不重建、不落盘空索引，保留最后一版摘要；loaded 保持 false，卷恢复后下次调用重试。
                log.warn("归档目录无文件但内存摘要非空，保留现有摘要不重建: {} 篇", summaries.size());
                return;
            }
            if (persisted == null || !actualFingerprints.equals(persisted.fingerprints())) {
                Map<String, ArchivedDocumentSummary> rebuilt = new LinkedHashMap<>();
                for (Path path : documentFiles) {
                    ArchivedDocument document = reader.apply(path);
                    if (document == null) {
                        continue;
                    }
                    String stem = stemOf(path);
                    if (!stem.equals(document.documentId())) {
                        log.warn("归档文件内容 id 与文件名不一致，跳过摘要重建: file={}, contentId={}",
                                stem, document.documentId());
                        continue;
                    }
                    rebuilt.put(document.documentId(), ArchivedDocumentSummary.of(document));
                }
                summaries.clear();
                summaries.putAll(rebuilt);
                fingerprints.clear();
                fingerprints.putAll(actualFingerprints);
                // 落盘失败也保留内存索引：本进程内仍可服务读取，下次启动按指纹重建
                persistAction.getAsBoolean();
                log.info("重建归档摘要索引: {} 篇", summaries.size());
            } else {
                summaries.clear();
                summaries.putAll(persisted.documents());
                fingerprints.clear();
                fingerprints.putAll(persisted.fingerprints());
            }
            // 全部成功后才标记已加载：中途异常（枚举、读取或落盘）不得让半初始化的
            // 索引在本进程内被当作有效缓存，下一次调用必须重试
            loaded = true;
        } finally {
            loading = false;
        }
    }

    /**
     * 让下一次 {@link #ensureLoaded} 重新比对磁盘指纹。
     *
     * <p>只清 {@code loaded} 标记、不清摘要与指纹：内存快照作为最后一版已知状态保留，
     * 供下一次加载的“不可见卷”守卫（0 文件而摘要非空时不重建为空）使用；文件非空时
     * 下一次加载仍会按指纹整体替换快照。索引加载一次后不再刷新（性能设计），外部新增/
     * 删除/替换只能靠显式重载进入摘要视图。先尝试落盘未写内容：落盘仍失败时保留内存
     * 状态，避免丢掉未持久化的更新。
     */
    void reload() {
        if (dirty) {
            flush();
            if (dirty) {
                log.warn("摘要索引仍有未落盘内容，跳过重载: {}", indexFile);
                return;
            }
        }
        loaded = false;
    }

    /**
     * 更新单篇摘要与指纹，并标记待落盘（达到批量间隔时立即落盘）。
     *
     * @param document 已写入磁盘的归档记录
     * @param file     归档文件路径（用于计算指纹）
     */
    void put(ArchivedDocument document, Path file) {
        summaries.put(document.documentId(), ArchivedDocumentSummary.of(document));
        fingerprints.put(document.documentId(), fingerprintOf(file));
        markDirty();
    }

    /**
     * 删除单篇摘要与指纹，并标记待落盘。
     *
     * @param documentId 文档 id
     */
    void remove(String documentId) {
        summaries.remove(documentId);
        fingerprints.remove(documentId);
        markDirty();
    }

    /**
     * 立即落盘待写摘要（批量操作边界可显式调用）；没有变更时为空操作。
     */
    void flush() {
        if (!dirty) {
            writesSinceFlush = 0;
            return;
        }
        // 先落盘再清标记：落盘失败时保留脏状态，下一次 flush 立即重试而不是再等一个间隔
        if (!persistAction.getAsBoolean()) {
            log.warn("归档摘要索引落盘失败，保留脏状态等待下次重试: {}", indexFile);
            return;
        }
        dirty = false;
        writesSinceFlush = 0;
    }

    /**
     * 全部摘要，按文档 id 升序。
     *
     * @return 摘要列表
     */
    List<ArchivedDocumentSummary> summariesSorted() {
        return summaries.values().stream()
                .sorted(Comparator.comparing(ArchivedDocumentSummary::documentId))
                .toList();
    }

    /**
     * 摘要集合相对给定文件 id 集合的不一致项（摘要多余或缺失）。
     *
     * @param fileIds 归档目录中实际存在的文档 id
     * @return 不一致的文档 id
     */
    Set<String> inconsistentIds(Set<String> fileIds) {
        Set<String> result = new LinkedHashSet<>();
        for (String documentId : summaries.keySet()) {
            if (!fileIds.contains(documentId)) {
                result.add(documentId);
            }
        }
        for (String documentId : fileIds) {
            if (!summaries.containsKey(documentId)) {
                result.add(documentId);
            }
        }
        return result;
    }

    /**
     * 标记摘要索引待落盘；达到 {@link #FLUSH_INTERVAL} 次写操作时强制落盘一次。
     */
    private void markDirty() {
        dirty = true;
        if (++writesSinceFlush >= FLUSH_INTERVAL) {
            flush();
        }
    }

    private IndexFile loadIndexFile() {
        if (!Files.isRegularFile(indexFile)) {
            return null;
        }
        try {
            IndexFile index = objectMapper.readValue(indexFile, IndexFile.class);
            if (index == null || index.version() != INDEX_VERSION || index.documents() == null
                    || index.fingerprints() == null
                    // 摘要必须是指纹的子集：重建时损坏/不可读文件只在指纹里，
                    // 要求一一对应会让这类索引永远无法复用（每次启动全量重建）
                    || !index.fingerprints().keySet().containsAll(index.documents().keySet())
                    || !entriesAreValid(index.documents())) {
                return null;
            }
            return index;
        } catch (Exception e) {
            log.warn("读取归档摘要索引失败，将重建: {} ({})", indexFile, e.toString());
            return null;
        }
    }

    /**
     * 全量重写摘要索引（临时文件 + 原子替换）。
     *
     * <p>写失败只告警并返回 false：索引可从原文重建，不影响归档数据本身；
     * 调用方据此保留脏状态，下次 flush 立即重试。
     *
     * <p>归档目录本身不存在时只告警并返回 false，绝不创建目录把已消失的归档
     * 复活出来（否则随后的空目录枚举会被误当成“全部可读”）；目录存在时才允许
     * 创建其下的 {@code .archive} 子目录。
     *
     * @return true 表示已落盘；false 表示写失败或归档目录不存在
     */
    boolean persist() {
        if (!Files.isDirectory(archiveDirectory)) {
            log.warn("归档目录不存在，跳过摘要索引落盘（不重建已消失的归档目录）: {}", archiveDirectory);
            return false;
        }
        Path temporary = null;
        try {
            Files.createDirectories(indexFile.getParent());
            temporary = Files.createTempFile(indexFile.getParent(), "archive-index", ".tmp");
            objectMapper.writeValue(temporary, new IndexFile(
                    INDEX_VERSION, new LinkedHashMap<>(summaries), new LinkedHashMap<>(fingerprints)));
            try {
                Files.move(temporary, indexFile,
                        StandardCopyOption.REPLACE_EXISTING,
                        StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(temporary, indexFile, StandardCopyOption.REPLACE_EXISTING);
            }
            return true;
        } catch (Exception e) {
            log.warn("写入归档摘要索引失败，下次读取将重建: {} ({})", indexFile, e.toString());
            return false;
        } finally {
            if (temporary != null) {
                try {
                    Files.deleteIfExists(temporary);
                } catch (IOException e) {
                    log.debug("清理归档摘要索引临时文件失败: {}", temporary, e);
                }
            }
        }
    }

    /**
     * 摘要条目语义校验：key 必须与内容 id 一致、摘要非 null。
     *
     * <p>只校验结构（非 null、keySet 相等）不够：{@code documentId} 为 null 会在排序时 NPE，
     * key 与内容错位会让 {@code listSummaries} 返回错误 id，而 {@code inconsistentIds}
     * 用 keySet 比较检测不到。
     */
    private static boolean entriesAreValid(Map<String, ArchivedDocumentSummary> documents) {
        for (Map.Entry<String, ArchivedDocumentSummary> entry : documents.entrySet()) {
            ArchivedDocumentSummary summary = entry.getValue();
            if (summary == null || summary.documentId() == null
                    || !summary.documentId().equals(entry.getKey())
                    || summary.metadata() == null) {
                return false;
            }
        }
        return true;
    }

    /**
     * 每篇归档文件的指纹（size:mtimeNanos）：同 id 内容变更时据此发现索引陈旧。
     *
     * <p>用纳秒而不是毫秒：同尺寸文件在 1ms 内被外部替换（备份恢复、rsync -t 保留 mtime）
     * 时毫秒精度可能不变，索引会误当缓存有效。
     */
    private static Map<String, String> fingerprintsOf(List<Path> files) {
        Map<String, String> result = new LinkedHashMap<>();
        for (Path path : files) {
            result.put(stemOf(path), fingerprintOf(path));
        }
        return result;
    }

    private static String stemOf(Path path) {
        String name = path.getFileName().toString();
        return name.substring(0, name.length() - ".json".length());
    }

    private static String fingerprintOf(Path path) {
        try {
            var attrs = Files.readAttributes(path, BasicFileAttributes.class);
            return attrs.size() + ":" + attrs.lastModifiedTime().to(TimeUnit.NANOSECONDS);
        } catch (IOException e) {
            return "?";
        }
    }

    /**
     * 摘要索引文件结构。
     */
    private record IndexFile(int version, Map<String, ArchivedDocumentSummary> documents,
                             Map<String, String> fingerprints) {
    }
}
