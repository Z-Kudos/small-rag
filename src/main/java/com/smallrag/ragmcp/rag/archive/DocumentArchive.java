package com.smallrag.ragmcp.rag.archive;

import com.smallrag.ragmcp.config.RagProperties;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * 基于文件系统的原始文档归档。
 *
 * <p>每个文档一个 JSON 文件，写入采用“临时文件 + 原子替换”，避免进程崩溃留下半截文件。
 * 归档只服务于自动重切：Qdrant 仍然是唯一的向量库，归档不参与检索。
 *
 * <p>另维护一份轻量摘要索引（{@code .archive/index.json}），避免 {@code rag_list}
 * 和启动重切每次都读取全部原文 JSON；索引缺失、版本不符或文档 id 集合不一致时自动重建。
 *
 * <p>摘要索引只是加速读的缓存：写操作只更新内存摘要并标记脏，每
 * {@value #INDEX_FLUSH_INTERVAL} 次写操作、显式 {@link #flush()} 或关停时批量落盘，
 * 避免批量导入 / 重建时每篇文档都全量重写索引（O(N²) 写放大）。
 * 进程在落盘前崩溃也是安全的：下次启动 {@code ensureIndex} 会按文件指纹发现索引陈旧，
 * 从原文文件重建，不丢数据。
 *
 * <p>目录不可写时降级为禁用（只告警，不阻断入库），此时自动重切不可用。
 * 运行期文档文件写入失败也会降级为禁用，且标志保留到进程重启。
 *
 * @author zjk
 */
@Component
@Slf4j
public class DocumentArchive {

    private static final int INDEX_VERSION = 1;
    private static final String INDEX_DIRECTORY = ".archive";
    private static final String INDEX_FILE = "index.json";
    /**
     * 摘要索引批量落盘间隔：每 N 次写操作强制落盘一次。
     *
     * <p>批量导入 / 重建通常是数百到数千次写，逐次落盘是 O(N²) 的全量 JSON 重写；
     * 保留一个有限的落盘间隔即可限制崩溃时的丢失窗口，索引本身可从原文重建。
     */
    private static final int INDEX_FLUSH_INTERVAL = 20;

    private final ObjectMapper objectMapper;
    private final Path directory;
    private final Path indexFile;
    private volatile boolean enabled;
    private final Map<String, ArchivedDocumentSummary> summaries = new LinkedHashMap<>();
    private final Map<String, String> fingerprints = new LinkedHashMap<>();
    private boolean indexLoaded;
    private boolean indexDirty;
    private int writesSinceIndexFlush;

    public DocumentArchive(ObjectMapper objectMapper, RagProperties properties) {
        this.objectMapper = objectMapper;
        this.directory = Paths.get(properties.getArchiveDir()).toAbsolutePath().normalize();
        this.indexFile = directory.resolve(INDEX_DIRECTORY).resolve(INDEX_FILE);
        try {
            Files.createDirectories(directory);
            // 仅创建目录不代表可写（例如只读挂载已存在目录），做一次真实写入探测
            Path probe = Files.createTempFile(directory, ".write-test", ".tmp");
            Files.deleteIfExists(probe);
            this.enabled = true;
            log.info("原始文档归档目录: {}", directory);
        } catch (IOException e) {
            this.enabled = false;
            log.warn("无法创建原始文档归档目录，自动重切将不可用: {} ({})", directory, e.toString());
        }
    }

    public boolean isEnabled() {
        return enabled;
    }

    /**
     * 归档目录路径（用于健康检查与诊断）。
     *
     * @return 绝对规范化路径
     */
    public Path directory() {
        return directory;
    }

    /**
     * 探测归档目录当前是否可写。
     *
     * <p>只读挂载下 {@link Files#isWritable(Path)} 可能仍返回 true，因此做一次真实写入探测。
     *
     * @return true 表示可写
     */
    public boolean isWritable() {
        if (!enabled) {
            return false;
        }
        try {
            Path probe = Files.createTempFile(directory, ".health-", ".tmp");
            Files.deleteIfExists(probe);
            return true;
        } catch (IOException e) {
            return false;
        }
    }

    /**
     * 保存或覆盖一篇原始文档。
     */
    public synchronized void save(String documentId, String text, Map<String, String> metadata, String chunkSignature) {
        if (!enabled) {
            return;
        }
        ensureIndex();
        ArchivedDocument document = new ArchivedDocument(
                documentId, text, metadata, chunkSignature, Instant.now().toString());
        write(document);
        summaries.put(documentId, ArchivedDocumentSummary.of(document));
        fingerprints.put(documentId, fingerprintOf(fileFor(documentId)));
        markIndexDirty();
    }

    /**
     * 立即把内存中的摘要索引落盘（批量操作边界可显式调用）。
     *
     * <p>没有待写内容时为空操作；索引可从原文重建，落盘失败只告警，不影响归档数据本身。
     */
    public synchronized void flush() {
        flushIndex();
    }

    /**
     * 关停时落盘最后一批摘要，避免白丢一个落盘间隔内的索引更新（丢失也可从原文重建）。
     */
    @PreDestroy
    void flushOnShutdown() {
        flush();
    }

    /**
     * 读取全部归档文档（含全文）；批量重建请优先使用 {@link #listSummaries()} + {@link #find(String)}。
     */
    public synchronized List<ArchivedDocument> listAll() {
        if (!enabled || !Files.isDirectory(directory)) {
            return List.of();
        }

        List<ArchivedDocument> documents = new ArrayList<>();
        for (Path path : documentFiles()) {
            ArchivedDocument document = readDocument(path);
            if (document != null) {
                documents.add(document);
            }
        }
        documents.sort(Comparator.comparing(ArchivedDocument::documentId));
        return documents;
    }

    /**
     * 读取全部归档文档的轻量摘要；不加载原文。
     *
     * @return 按文档 id 升序排列的摘要
     */
    public synchronized List<ArchivedDocumentSummary> listSummaries() {
        if (!enabled) {
            return List.of();
        }
        ensureIndex();
        return summaries.values().stream()
                .sorted(Comparator.comparing(ArchivedDocumentSummary::documentId))
                .toList();
    }

    /**
     * 按文档 id 读取归档记录。
     */
    public synchronized Optional<ArchivedDocument> find(String documentId) {
        if (!enabled) {
            return Optional.empty();
        }
        Path path = fileFor(documentId);
        if (!Files.isRegularFile(path)) {
            return Optional.empty();
        }
        return Optional.ofNullable(readDocument(path));
    }

    /**
     * 校验归档目录内每个文档文件都可读，且与摘要索引一一对应。
     *
     * <p>摘要索引重建时会静默跳过损坏文件，因此只检查 {@link #listSummaries()} 无法发现
     * “文件存在但读不出来”的文档；清空向量库这类不可逆操作前必须直接扫描文件。
     *
     * @return 不可读或索引不一致的文档 id（升序）；空表示全部可读
     */
    public synchronized List<String> verifyAllReadable() {
        if (!enabled) {
            return List.of();
        }
        ensureIndex();
        Set<String> unreadable = new LinkedHashSet<>();
        Set<String> fileIds = new LinkedHashSet<>();
        for (Path path : documentFiles()) {
            String name = path.getFileName().toString();
            String documentId = name.substring(0, name.length() - ".json".length());
            fileIds.add(documentId);
            if (readDocument(path) == null) {
                unreadable.add(documentId);
            }
        }
        // 摘要与文件集合不一致同样不可信：索引可能已经静默漏掉损坏文件
        for (String documentId : summaries.keySet()) {
            if (!fileIds.contains(documentId)) {
                unreadable.add(documentId);
            }
        }
        for (String documentId : fileIds) {
            if (!summaries.containsKey(documentId)) {
                unreadable.add(documentId);
            }
        }
        return unreadable.stream().sorted().toList();
    }

    /**
     * 更新文档最近一次成功切分时的配置签名。
     */
    public synchronized void markIndexed(String documentId, String chunkSignature) {
        if (!enabled) {
            return;
        }
        ensureIndex();
        Path path = fileFor(documentId);
        if (!Files.isRegularFile(path)) {
            log.warn("归档文档不存在，无法更新切分签名: {}", documentId);
            return;
        }
        try {
            ArchivedDocument current = objectMapper.readValue(path, ArchivedDocument.class);
            ArchivedDocument updated = new ArchivedDocument(
                    current.documentId(),
                    current.text(),
                    current.metadata(),
                    chunkSignature,
                    Instant.now().toString());
            write(updated);
            summaries.put(documentId, ArchivedDocumentSummary.of(updated));
            fingerprints.put(documentId, fingerprintOf(path));
            markIndexDirty();
        } catch (Exception e) {
            throw new IllegalStateException("更新归档文档切分签名失败: " + documentId, e);
        }
    }

    /**
     * 更新单篇归档的元数据键（读-改-写），保留原文、切分签名与 {@code updatedAt}。
     *
     * <p>用于 TTL 防饿死标记：标记不参与 {@code updatedAt} 判定，重新入库 / 重切刷新
     * {@code updatedAt} 后标记自然失效。
     *
     * @param documentId 文档 id
     * @param key        元数据键
     * @param value      元数据值
     * @return true 表示已写入；归档禁用或归档文件不存在时为 false（只告警）
     */
    public synchronized boolean markMetadata(String documentId, String key, String value) {
        if (!enabled) {
            return false;
        }
        ensureIndex();
        Path path = fileFor(documentId);
        if (!Files.isRegularFile(path)) {
            log.warn("归档文档不存在，无法更新元数据: {}", documentId);
            return false;
        }
        try {
            ArchivedDocument current = objectMapper.readValue(path, ArchivedDocument.class);
            Map<String, String> metadata = new LinkedHashMap<>(current.metadata());
            metadata.put(key, value);
            ArchivedDocument updated = new ArchivedDocument(
                    current.documentId(),
                    current.text(),
                    metadata,
                    current.chunkSignature(),
                    current.updatedAt());
            write(updated);
            summaries.put(documentId, ArchivedDocumentSummary.of(updated));
            fingerprints.put(documentId, fingerprintOf(path));
            markIndexDirty();
            return true;
        } catch (Exception e) {
            throw new IllegalStateException("更新归档文档元数据失败: " + documentId, e);
        }
    }

    /**
     * 删除归档；入库失败时用于回滚。
     *
     * @return true 表示文件已删除或本就不存在；归档禁用时返回 false
     */
    public synchronized boolean delete(String documentId) {
        if (!enabled) {
            return false;
        }
        ensureIndex();
        try {
            Files.deleteIfExists(fileFor(documentId));
            summaries.remove(documentId);
            fingerprints.remove(documentId);
            markIndexDirty();
            return true;
        } catch (Exception e) {
            log.warn("删除归档文档失败: docId={}, 原因={}", documentId, e.toString());
            return false;
        }
    }

    private void ensureIndex() {
        if (indexLoaded) {
            return;
        }
        // 先置位，避免 rebuild 过程中递归调用
        indexLoaded = true;
        IndexFile loaded = loadIndexFile();
        // 指纹（size+mtime）不一致也必须重建：同 id 文件外部替换时 id 集合不变，
        // 仅靠 id 集合会沿用陈旧摘要（驱动 TTL 误判/漏重切）
        Map<String, String> actualFingerprints = fingerprintsOf(documentFiles());
        if (loaded == null || !actualFingerprints.equals(loaded.fingerprints())) {
            summaries.clear();
            for (Path path : documentFiles()) {
                ArchivedDocument document = readDocument(path);
                if (document == null) {
                    continue;
                }
                String stem = path.getFileName().toString();
                stem = stem.substring(0, stem.length() - ".json".length());
                if (!stem.equals(document.documentId())) {
                    log.warn("归档文件内容 id 与文件名不一致，跳过摘要重建: file={}, contentId={}",
                            stem, document.documentId());
                    continue;
                }
                summaries.put(document.documentId(), ArchivedDocumentSummary.of(document));
            }
            fingerprints.clear();
            fingerprints.putAll(actualFingerprints);
            persistIndex();
            log.info("重建归档摘要索引: {} 篇", summaries.size());
        } else {
            summaries.clear();
            summaries.putAll(loaded.documents());
            fingerprints.clear();
            fingerprints.putAll(loaded.fingerprints());
        }
    }

    private IndexFile loadIndexFile() {
        if (!Files.isRegularFile(indexFile)) {
            return null;
        }
        try {
            IndexFile index = objectMapper.readValue(indexFile, IndexFile.class);
            if (index == null || index.version() != INDEX_VERSION || index.documents() == null
                    || index.fingerprints() == null) {
                return null;
            }
            return index;
        } catch (Exception e) {
            log.warn("读取归档摘要索引失败，将重建: {} ({})", indexFile, e.toString());
            return null;
        }
    }

    /**
     * 标记摘要索引待落盘；达到 {@link #INDEX_FLUSH_INTERVAL} 次写操作时强制落盘一次。
     *
     * <p>调用方必须持有对象监视器（本类写路径均为 synchronized 方法）。
     */
    private void markIndexDirty() {
        indexDirty = true;
        if (++writesSinceIndexFlush >= INDEX_FLUSH_INTERVAL) {
            flushIndex();
        }
    }

    /**
     * 把待落盘的摘要索引写入磁盘；没有变更时为空操作。
     *
     * <p>索引只是缓存：即使这里写失败或进程随后崩溃，下次启动也会从原文文件重建。
     */
    private void flushIndex() {
        writesSinceIndexFlush = 0;
        if (!indexDirty) {
            return;
        }
        indexDirty = false;
        persistIndex();
    }

    /**
     * 全量重写摘要索引。
     *
     * <p>包私有是为了让测试子类统计落盘次数（见 {@code DocumentArchiveTest.CountingArchive}）。
     */
    void persistIndex() {
        if (!enabled) {
            return;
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
        } catch (Exception e) {
            log.warn("写入归档摘要索引失败，下次读取将重建: {} ({})", indexFile, e.toString());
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
     * 每篇归档文件的指纹（size:mtimeMillis）：同 id 内容变更时据此发现索引陈旧。
     */
    private Map<String, String> fingerprintsOf(List<Path> files) {
        Map<String, String> result = new LinkedHashMap<>();
        for (Path path : files) {
            String name = path.getFileName().toString();
            String id = name.substring(0, name.length() - ".json".length());
            result.put(id, fingerprintOf(path));
        }
        return result;
    }

    private static String fingerprintOf(Path path) {
        try {
            var attrs = Files.readAttributes(path, BasicFileAttributes.class);
            return attrs.size() + ":" + attrs.lastModifiedTime().toMillis();
        } catch (IOException e) {
            return "?";
        }
    }

    private List<Path> documentFiles() {
        if (!enabled || !Files.isDirectory(directory)) {
            return List.of();
        }
        try (var paths = Files.list(directory)) {
            return paths.filter(Files::isRegularFile)
                    .filter(path -> path.getFileName().toString().endsWith(".json"))
                    .filter(DocumentArchive::isDocumentFile)
                    .sorted()
                    .toList();
        } catch (IOException e) {
            log.warn("读取原始文档归档目录失败: {} ({})", directory, e.toString());
            return List.of();
        }
    }

    private static boolean isDocumentFile(Path path) {
        String name = path.getFileName().toString();
        try {
            UUID.fromString(name.substring(0, name.length() - ".json".length()));
            return true;
        } catch (RuntimeException e) {
            return false;
        }
    }

    private ArchivedDocument readDocument(Path path) {
        try {
            ArchivedDocument document = objectMapper.readValue(path, ArchivedDocument.class);
            if (document.documentId() == null
                    || document.text() == null
                    || document.text().isBlank()) {
                log.warn("跳过不完整的归档文件: {}", path);
                return null;
            }
            return document;
        } catch (Exception e) {
            log.warn("跳过损坏的归档文件: {} ({})", path, e.toString());
            return null;
        }
    }

    private void write(ArchivedDocument document) {
        Path target = fileFor(document.documentId());
        Path temporary = null;
        try {
            temporary = Files.createTempFile(directory, document.documentId(), ".json.tmp");
            objectMapper.writeValue(temporary, document);
            try {
                Files.move(temporary, target,
                        StandardCopyOption.REPLACE_EXISTING,
                        StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(temporary, target, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (Exception e) {
            // 文档文件写入失败即降级：后续归档操作只告警跳过，标志保留到进程重启
            enabled = false;
            log.warn("写入归档文档失败，归档降级为禁用（保留到重启）: docId={}, 原因={}",
                    document.documentId(), e.toString());
            throw new IllegalStateException("写入归档文档失败: " + document.documentId(), e);
        } finally {
            if (temporary != null) {
                try {
                    Files.deleteIfExists(temporary);
                } catch (IOException e) {
                    log.debug("清理归档临时文件失败: {}", temporary, e);
                }
            }
        }
    }

    private Path fileFor(String documentId) {
        try {
            UUID.fromString(documentId);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("非法文档 id: " + documentId, e);
        }
        return directory.resolve(documentId + ".json");
    }

    /**
     * 摘要索引文件结构。
     */
    private record IndexFile(int version, Map<String, ArchivedDocumentSummary> documents,
                             Map<String, String> fingerprints) {
    }
}
