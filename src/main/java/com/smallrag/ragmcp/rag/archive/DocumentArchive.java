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

/**
 * 基于文件系统的原始文档归档。
 *
 * <p>每个文档一个 JSON 文件，写入采用“临时文件 + 原子替换”，避免进程崩溃留下半截文件。
 * 归档只服务于自动重切：Qdrant 仍然是唯一的向量库，归档不参与检索。
 *
 * <p>另维护一份轻量摘要索引（{@code .archive/index.json}），避免 {@code rag_list}
 * 和启动重切每次都读取全部原文 JSON；索引的加载/重建/指纹/批量落盘由
 * {@link ArchiveSummaryIndex} 负责，本类只做委托。
 *
 * <p>摘要索引只是加速读的缓存：写操作只更新内存摘要并标记脏，每
 * {@value ArchiveSummaryIndex#FLUSH_INTERVAL} 次写操作、显式 {@link #flush()} 或关停时批量落盘，
 * 避免批量导入 / 重建时每篇文档都全量重写索引（O(N²) 写放大）。
 * 进程在落盘前崩溃也是安全的：下次启动 {@code ensureIndex} 会按文件指纹发现索引陈旧，
 * 从原文文件重建，不丢数据。
 *
 * <p>目录不可写时降级为禁用（只告警，不阻断入库），此时自动重切不可用。
 * 运行期文档文件写入失败也会降级为禁用，且标志保留到进程重启。
 *
 * <p>入口契约：
 * <ul>
 *   <li>写操作（{@link #save}、{@link #markIndexed}、{@link #markMetadata}、{@link #delete}）
 *       对非法 id 抛 {@link IllegalArgumentException}；{@code save} 还要求原文非空；</li>
 *   <li>归档禁用时写操作为 no-op（{@code delete}/{@code markMetadata} 返回 false，其余静默跳过）；</li>
 *   <li>{@link #find} 对非法或不存在的 id 统一返回 {@link Optional#empty()}；</li>
 *   <li>{@code delete} 的 false 只表示归档禁用或 IO 失败，不代表 id 非法。</li>
 * </ul>
 *
 * @author zjk
 */
@Component
@Slf4j
public class DocumentArchive {

    private final ObjectMapper objectMapper;
    private final Path directory;
    private final ArchiveSummaryIndex index;
    private volatile boolean enabled;

    public DocumentArchive(ObjectMapper objectMapper, RagProperties properties) {
        this.objectMapper = objectMapper;
        this.directory = Paths.get(properties.getArchiveDir()).toAbsolutePath().normalize();
        // 落盘动作回指本类的 persistIndex：既保留 enabled 降级判断，也保留测试子类计数接缝
        this.index = new ArchiveSummaryIndex(objectMapper, directory, this::persistIndex);
        Path probe = null;
        try {
            Files.createDirectories(directory);
            // 仅创建目录不代表可写（例如只读挂载已存在目录），做一次真实写入探测
            probe = Files.createTempFile(directory, ".write-test", ".tmp");
            Files.deleteIfExists(probe);
            probe = null;
            this.enabled = true;
            log.info("原始文档归档目录: {}", directory);
        } catch (IOException e) {
            this.enabled = false;
            log.warn("无法创建原始文档归档目录，自动重切将不可用: {} ({})", directory, e.toString());
        } finally {
            // 删除失败也必须清理探测文件：只读/满盘文件系统上会不断累积
            if (probe != null) {
                try {
                    Files.deleteIfExists(probe);
                } catch (IOException e) {
                    log.debug("清理归档写探测文件失败: {}", probe, e);
                }
            }
        }
    }

    public boolean isEnabled() {
        return enabled;
    }

    /**
     * 保存或覆盖一篇原始文档。
     *
     * <p>先校验 id 与原文再加载索引：非法参数不应触发一次可能很重的目录扫描。
     * 空原文拒绝写入——归档里每个文件都必须能被 {@code readDocument} 读回。
     *
     * @throws IllegalArgumentException id 非法或原文为空
     */
    public synchronized void save(String documentId, String text, Map<String, String> metadata, String chunkSignature) {
        if (!enabled) {
            return;
        }
        if (!isValidDocumentId(documentId)) {
            throw new IllegalArgumentException("非法文档 id: " + documentId);
        }
        if (text == null || text.isBlank()) {
            throw new IllegalArgumentException("归档原文不能为空: " + documentId);
        }
        ensureIndex();
        ArchivedDocument document = new ArchivedDocument(
                documentId, text, metadata, chunkSignature, Instant.now().toString());
        write(document);
        index.put(document, fileFor(documentId));
    }

    /**
     * 立即把内存中的摘要索引落盘（批量操作边界可显式调用）。
     *
     * <p>没有待写内容时为空操作；索引可从原文重建，落盘失败只告警，不影响归档数据本身。
     */
    public synchronized void flush() {
        index.flush();
    }

    /**
     * 关停时落盘最后一批摘要，避免白丢一个落盘间隔内的索引更新（丢失也可从原文重建）。
     *
     * <p>{@link ArchiveSummaryIndex} 是普通协作者而非 Spring bean，{@code @PreDestroy}
     * 仍由本类承载，保证关停时恰好 flush 一次。
     */
    @PreDestroy
    void flushOnShutdown() {
        flush();
    }

    /**
     * 读取全部归档文档（含全文）；批量重建请优先使用 {@link #listSummaries()} + {@link #find(String)}。
     */
    public synchronized List<ArchivedDocument> listAll() {
        if (!enabled) {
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
     * @throws IllegalStateException 归档目录无法枚举，或原文读取发生 IO 失败（索引保持未加载，可重试）
     */
    public synchronized List<ArchivedDocumentSummary> listSummaries() {
        if (!enabled) {
            return List.of();
        }
        ensureIndex();
        return index.summariesSorted();
    }

    /**
     * 按文档 id 读取归档记录；非法 id 与不存在的 id 一样返回空（Optional 语义统一）。
     *
     * <p>例外：归档文件存在但 IO 读取失败（权限、磁盘错误）时抛
     * {@link IllegalStateException}，不把瞬时错误伪装成“不存在”。
     */
    public synchronized Optional<ArchivedDocument> find(String documentId) {
        if (!enabled || !isValidDocumentId(documentId)) {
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
     * 校验前显式重载摘要索引，外部改动（恢复备份、手工清理）不会被旧快照掩盖。
     *
     * <p>归档目录不存在、或目录为空但已知摘要非空时，返回全部已知摘要 id：
     * 卷暂时不可见不能被当成“全部已删除且全部可读”，调用方据此必须拒绝清空。
     * 已知摘要也包括索引未加载但内存保留的最后一版摘要：先快照再加载索引，
     * 目录已消失时直接返回快照，不会先在目录枚举处抛错而够不到这些 id。
     *
     * @return 不可读或索引不一致的文档 id（升序）；空表示全部可读
     * @throws IllegalStateException 归档不可用（无法完成校验，不能当作“全部可读”），
     *                               或归档目录无法枚举、原文读取发生 IO 失败
     */
    public synchronized List<String> verifyAllReadable() {
        if (!enabled) {
            // 空列表的契约是“全部可读”，归档禁用时实际是“没有检查”：
            // 在不可逆操作前必须显式失败，而不是给出虚假的安全结论
            throw new IllegalStateException("原始文档归档不可用，无法校验可读性: " + directory);
        }
        // 先快照内存中已知的摘要 id，再调用 ensureIndex：索引未加载但保留着最后一版摘要时
        // （0 文件守卫后的状态），目录若已消失，ensureIndex 会先经目录枚举抛错，
        // 快照取晚了就够不到这些 id——必须在它之前取，并据此直接返回。
        Set<String> knownIds = new LinkedHashSet<>();
        for (ArchivedDocumentSummary summary : index.summariesSorted()) {
            knownIds.add(summary.documentId());
        }
        if (!knownIds.isEmpty() && !Files.isDirectory(directory)) {
            log.warn("原始文档归档目录不存在，{} 篇已知摘要全部视为不可读: {}",
                    knownIds.size(), directory);
            return knownIds.stream().sorted().toList();
        }
        ensureIndex();
        // 从未加载过的实例首次加载后才拿到摘要：并入已知集合，后续空目录兜底不漏报
        for (ArchivedDocumentSummary summary : index.summariesSorted()) {
            knownIds.add(summary.documentId());
        }
        index.reload();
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
        unreadable.addAll(index.inconsistentIds(fileIds));
        if (fileIds.isEmpty() && !knownIds.isEmpty()) {
            // 空挂载点兜底：即便重载后摘要被换成空集，已知 id 仍必须全部报不可读
            unreadable.addAll(knownIds);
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
        // 先校验 id 再加载索引：非法参数不应触发一次可能很重的目录扫描
        Path path = fileFor(documentId);
        ensureIndex();
        if (!Files.isRegularFile(path)) {
            log.warn("归档文档不存在，无法更新切分签名: {}", documentId);
            // F-5-5：与 markMetadata 对齐——文件已消失时陈旧摘要必须移除并落盘，
            // 否则 listSummaries/TTL 预检会一直看到已消失的文档
            index.remove(documentId);
            index.flush();
            return;
        }
        try {
            updateArchived(path, current -> new ArchivedDocument(
                    current.documentId(),
                    current.text(),
                    current.metadata(),
                    chunkSignature,
                    Instant.now().toString()));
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
     * @throws IllegalArgumentException 键或值为 null（归档记录会丢弃 null 值，返回 true 是假回执）
     */
    public synchronized boolean markMetadata(String documentId, String key, String value) {
        if (key == null || value == null) {
            throw new IllegalArgumentException("元数据键与值都不能为 null: key=" + key);
        }
        if (!enabled) {
            return false;
        }
        // 先校验 id 再加载索引：非法参数不应触发一次可能很重的目录扫描
        Path path = fileFor(documentId);
        ensureIndex();
        if (!Files.isRegularFile(path)) {
            log.warn("归档文档不存在，无法更新元数据: {}", documentId);
            // 摘要索引里的陈旧条目必须移除并落盘：否则 TTL 每轮都会对同一个已消失的
            // 文档重复判定过期，调用方也永远看不到它消失
            index.remove(documentId);
            index.flush();
            return false;
        }
        try {
            updateArchived(path, current -> {
                Map<String, String> metadata = new LinkedHashMap<>(current.metadata());
                metadata.put(key, value);
                return new ArchivedDocument(
                        current.documentId(),
                        current.text(),
                        metadata,
                        current.chunkSignature(),
                        current.updatedAt());
            });
            return true;
        } catch (Exception e) {
            throw new IllegalStateException("更新归档文档元数据失败: " + documentId, e);
        }
    }

    /**
     * 批量把全部归档文档的切分签名置为 {@code null}，让启动自动重切重新处理它们。
     *
     * <p>全量重建清空向量库之前调用：任务中断、失败、被撤销或进程重启时，未重处理的文档
     * 若保留旧签名，启动自愈会误判“已是最新”而跳过，向量就永久缺失。已处理的文档
     * 随后由 {@link #markIndexed(String, String)} 写回当前签名。
     *
     * <p>逐篇读-改-写（保留原文、元数据与 {@code updatedAt}），摘要索引只在最后落盘一次。
     * 遍历摘要与真实文件两者的并集（F-5-4）：摘要索引会静默跳过损坏文件，只遍历
     * 摘要会漏掉这类文件，清空向量后启动自愈又会因其旧签名跳过它。
     * <b>Fail-closed</b>：任一篇失效失败（归档降级、读写失败、文件缺失）都立即上抛，
     * 调用方必须在不可逆清空向量库之前中止；部分失效是安全的，启动自愈只会多做一次重切。
     * 例外：末尾 {@code index.flush()} 摘要索引落盘失败不抛——只告警并保留脏状态待下次重试，
     * 逐篇文档文件已原子落盘且索引可从原文文件重建，故不影响本次失效结果。
     *
     * @return 已失效的文档数
     * @throws IllegalStateException 归档不可用，或任一篇文档无法失效
     */
    public synchronized int invalidateAllSignatures() {
        if (!enabled) {
            throw new IllegalStateException("原始文档归档不可用，无法失效切分签名: " + directory);
        }
        ensureIndex();
        // 摘要 ∪ 文件：摘要漏掉的文件也要失效；文件侧取规范文件名的 stem（与摘要去重）
        Set<String> documentIds = new LinkedHashSet<>();
        for (ArchivedDocumentSummary summary : index.summariesSorted()) {
            documentIds.add(summary.documentId());
        }
        for (Path file : documentFiles()) {
            documentIds.add(documentIdOf(file));
        }
        int invalidated = 0;
        for (String documentId : documentIds) {
            Path path = fileFor(documentId);
            if (!Files.isRegularFile(path)) {
                throw new IllegalStateException("归档文档不存在，无法失效切分签名: " + documentId);
            }
            ArchivedDocument current;
            try {
                current = readDocument(path);
            } catch (RuntimeException e) {
                throw new IllegalStateException("失效归档切分签名失败: " + documentId, e);
            }
            if (current == null || !documentId.equals(current.documentId())) {
                // 不可读或内容 id 与文件名不一致：不能按文件名猜身份，fail-closed 上抛
                throw new IllegalStateException(
                        "归档文档不可读或内容 id 与文件名不一致，无法失效切分签名: " + documentId);
            }
            try {
                ArchivedDocument updated = new ArchivedDocument(
                        current.documentId(),
                        current.text(),
                        current.metadata(),
                        null,
                        current.updatedAt());
                write(updated);
                index.put(updated, path);
            } catch (Exception e) {
                throw new IllegalStateException("失效归档切分签名失败: " + documentId, e);
            }
            invalidated++;
        }
        index.flush();
        log.info("已失效 {} 篇归档文档的切分签名，启动自愈将重新切分", invalidated);
        return invalidated;
    }

    /**
     * 把单篇归档的签名复位为 {@code null}，让启动自动重切按原文重建（F-3-7 统一实现）。
     *
     * <p>失败路径可能已经删除了旧向量或留下重复片段：若归档仍保留当前签名，启动自愈会
     * 误判文档已是最新而永久跳过。复位本身失败只告警，不能覆盖正在传播的原始异常，
     * 也不能改变删除/重切结果。{@code document} 为 null（归档不可读）时为空操作。
     *
     * @param document 已读取的归档文档，可为 null
     */
    public synchronized void resetSignatureQuietly(ArchivedDocument document) {
        if (document == null) {
            return;
        }
        try {
            save(document.documentId(), document.text(), document.metadata(), null);
        } catch (RuntimeException e) {
            log.warn("复位归档签名失败，需手动重建: docId={}, 原因={}",
                    document.documentId(), e.toString());
        }
    }

    /**
     * 读-改-写单篇归档并同步摘要索引：元数据与签名入口共用同一流程，
     * 只在变换函数里表达“是否刷新 updatedAt”等差异。
     */
    private void updateArchived(Path path, java.util.function.UnaryOperator<ArchivedDocument> updater)
            throws IOException {
        ArchivedDocument current = objectMapper.readValue(path, ArchivedDocument.class);
        ArchivedDocument updated = updater.apply(current);
        write(updated);
        index.put(updated, path);
    }

    /**
     * 删除归档。
     *
     * <p>删除失败时文件仍在、摘要索引不变：调用方可读取原文并把切分签名复位为
     * {@code null}，让启动自动重切恢复向量，而不是停留在“归档在、向量无”的半删除态。
     *
     * @return true 表示文件已删除或本就不存在；false 表示归档禁用或删除失败
     * @throws IllegalArgumentException 文档 id 非法（与 save / markIndexed 一致，而不是静默 false）
     */
    public synchronized boolean delete(String documentId) {
        if (!enabled) {
            return false;
        }
        if (!isValidDocumentId(documentId)) {
            throw new IllegalArgumentException("非法文档 id: " + documentId);
        }
        ensureIndex();
        try {
            Files.deleteIfExists(fileFor(documentId));
            index.remove(documentId);
            return true;
        } catch (Exception e) {
            log.warn("删除归档文档失败: docId={}, 原因={}", documentId, e.toString());
            return false;
        }
    }

    private void ensureIndex() {
        // 传供应者而不是已枚举的列表：索引已加载时不得再扫描目录
        index.ensureLoaded(this::documentFiles, this::readDocument);
    }

    /**
     * 全量重写摘要索引。
     *
     * <p>包私有是为了让测试子类统计落盘次数（见 {@code DocumentArchiveTest.CountingArchive}）；
     * 实际写入委托给 {@link ArchiveSummaryIndex}。
     */
    boolean persistIndex() {
        if (!enabled) {
            return false;
        }
        return index.persist();
    }

    /**
     * 归档目录中的文档文件（UUID 文件名 + {@code .json}）。
     *
     * <p>目录枚举失败必须显式报错而不是返回空列表：空列表会被摘要索引当成
     * “全部文档已删除”，从而清空并落盘空索引，而索引一旦标记已加载便不再重试。
     * 抛出后索引保持未加载状态，下一次调用会重新枚举。
     *
     * <p>包私有是为了让测试子类统计目录枚举次数（见 {@code DocumentArchiveTest.CountingArchive}）。
     *
     * @throws IllegalStateException 归档目录无法枚举（权限、IO 错误等）
     */
    List<Path> documentFiles() {
        if (!enabled) {
            return List.of();
        }
        if (!Files.isDirectory(directory)) {
            // 目录被删除/替换/未挂载 ≠ 空归档：空列表会被摘要索引当成“全部文档已删除”
            throw new IllegalStateException("原始文档归档目录不存在或不可访问: " + directory);
        }
        try (var paths = Files.list(directory)) {
            return paths.filter(Files::isRegularFile)
                    .filter(path -> path.getFileName().toString().endsWith(".json"))
                    .filter(DocumentArchive::isDocumentFile)
                    .sorted()
                    .toList();
        } catch (IOException e) {
            throw new IllegalStateException("读取原始文档归档目录失败: " + directory, e);
        }
    }

    private static boolean isDocumentFile(Path path) {
        return isValidDocumentId(documentIdOf(path));
    }

    /** 归档文件路径 → 文件名 stem（去 {@code .json} 后缀）；调用方须先确认是文档文件。 */
    private static String documentIdOf(Path path) {
        String name = path.getFileName().toString();
        return name.substring(0, name.length() - ".json".length());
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
            if (isIoFailure(e)) {
                // 权限 / 磁盘等瞬时错误不能当成“损坏并跳过”：否则摘要索引会静默丢掉
                // 这篇文档，TTL 与重建再也看不到它。向上抛出让 loaded 保持未置位并重试。
                throw new IllegalStateException("读取归档文件失败: " + path, e);
            }
            log.warn("跳过损坏的归档文件: {} ({})", path, e.toString());
            return null;
        }
    }

    /**
     * 失败链上是否包含 {@link IOException}：区分“读不到”（可重试）与“内容损坏”（跳过）。
     *
     * <p>Jackson 3 的 IO 失败可能被包装成运行时异常，因此沿 cause 链判定，
     * 而不是只看最外层类型。
     */
    private static boolean isIoFailure(Throwable failure) {
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (cause instanceof IOException) {
                return true;
            }
            if (cause.getCause() == cause) {
                break;
            }
        }
        return false;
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
        if (!isValidDocumentId(documentId)) {
            throw new IllegalArgumentException("非法文档 id: " + documentId);
        }
        return directory.resolve(documentId + ".json");
    }

    /**
     * 严格校验：必须是 {@link UUID#toString()} 的规范小写形态（F-5-3）。
     *
     * <p>{@code UUID.fromString} 是宽松解析（{@code 1-1-1-1-1}、大写、缺省字段都成功），
     * 而 {@code DocumentReindexer.requireDocumentId} / {@code PointIds} 要求解析后能还原为
     * 同一规范字符串；同一 UUID 的不同拼写落到不同归档文件会造成身份不一致。
     */
    private static boolean isValidDocumentId(String documentId) {
        if (documentId == null) {
            return false;
        }
        try {
            return UUID.fromString(documentId).toString().equals(documentId);
        } catch (IllegalArgumentException e) {
            return false;
        }
    }
}
