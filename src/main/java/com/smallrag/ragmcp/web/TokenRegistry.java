package com.smallrag.ragmcp.web;

import lombok.extern.slf4j.Slf4j;
import tools.jackson.databind.ObjectMapper;

import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * 刷新令牌与永久令牌的登记表：只保存令牌 id（JWT 的 {@code jti}）与元数据，
 * 从不保存令牌本身，泄露该文件也无法伪造令牌。
 *
 * <p>两种记录：
 * <ul>
 *   <li>{@link Kind#REFRESH}：登录时签发，有有效期，刷新时一次性轮换（旧的立即撤销）。</li>
 *   <li>{@link Kind#PERMANENT}：用户在配置页显式创建，不过期，用于 MCP 等长期客户端，
 *       可随时撤销；令牌原文只在创建时返回一次。</li>
 * </ul>
 *
 * <p>登记表持久化到单个 JSON 文件（临时文件 + 原子替换），重启后仍然有效；
 * 文件损坏只告警并从空表开始，不阻止启动。所有方法串行化：单用户规模下
 * 全量重写文件足够简单可靠。
 *
 * @author zjk
 */
@Slf4j
public class TokenRegistry {

    /**
     * 令牌用途。
     */
    public enum Kind {
        /** 登录会话的刷新令牌。 */
        REFRESH,
        /** 长期 API 令牌（MCP 客户端等）。 */
        PERMANENT
    }

    /**
     * 一条令牌登记记录。
     *
     * @param id         令牌 id（JWT {@code jti}）
     * @param name       展示名
     * @param kind       用途
     * @param createdAt  创建时间
     * @param lastUsedAt 最近使用时间，可为 null
     * @param expiresAt  过期时间；永久令牌为 null
     */
    public record TokenRecord(String id, String name, Kind kind, Instant createdAt,
            Instant lastUsedAt, Instant expiresAt) {

        boolean expiredAt(Instant now) {
            return expiresAt != null && !expiresAt.isAfter(now);
        }
    }

    /**
     * 最近使用时间的落盘节流：每请求都重写文件没有意义。
     */
    private static final long TOUCH_PERSIST_SECONDS = 300;

    private final Path file;
    private final ObjectMapper objectMapper;
    private final Map<String, TokenRecord> tokens = new LinkedHashMap<>();

    /**
     * @param file         持久化文件
     * @param objectMapper JSON 序列化
     */
    public TokenRegistry(Path file, ObjectMapper objectMapper) {
        this.file = file.toAbsolutePath().normalize();
        this.objectMapper = objectMapper;
        log.info("访问令牌登记表: {}", file);
        load();
    }

    /**
     * 新建一条登记记录。
     *
     * @param kind 用途
     * @param name 展示名
     * @param ttl  有效期；null 表示永久
     * @return 新记录（id 即 JWT 的 jti）
     */
    public synchronized TokenRecord create(Kind kind, String name, Duration ttl) {
        Instant now = Instant.now();
        TokenRecord record = new TokenRecord(UUID.randomUUID().toString(), name, kind, now, now,
                ttl == null ? null : now.plus(ttl));
        tokens.put(record.id(), record);
        persist();
        return record;
    }

    /**
     * 查找仍然有效的记录：存在、用途匹配、未过期。
     *
     * @param id   令牌 id
     * @param kind 期望用途
     * @return 有效记录
     */
    public synchronized Optional<TokenRecord> findActive(String id, Kind kind) {
        if (id == null) {
            return Optional.empty();
        }
        TokenRecord record = tokens.get(id);
        if (record == null || record.kind() != kind) {
            return Optional.empty();
        }
        if (record.expiredAt(Instant.now())) {
            tokens.remove(id);
            persist();
            return Optional.empty();
        }
        return Optional.of(record);
    }

    /**
     * 记录一次使用；5 分钟内不重复落盘。
     *
     * @param id 令牌 id
     */
    public synchronized void touch(String id) {
        TokenRecord record = tokens.get(id);
        if (record == null) {
            return;
        }
        Instant now = Instant.now();
        if (record.lastUsedAt() != null
                && record.lastUsedAt().isAfter(now.minusSeconds(TOUCH_PERSIST_SECONDS))) {
            return;
        }
        tokens.put(id, new TokenRecord(record.id(), record.name(), record.kind(),
                record.createdAt(), now, record.expiresAt()));
        persist();
    }

    /**
     * 撤销（删除）一条记录：刷新令牌立即失效，永久令牌立即失去访问权。
     *
     * @param id 令牌 id
     * @return 是否确实删除了记录
     */
    public synchronized boolean revoke(String id) {
        if (id == null || tokens.remove(id) == null) {
            return false;
        }
        persist();
        return true;
    }

    /**
     * 列出全部未过期记录（新创建在前），并顺手清理已过期项。
     *
     * @return 记录列表
     */
    public synchronized List<TokenRecord> list() {
        if (purgeExpired()) {
            persist();
        }
        List<TokenRecord> records = new ArrayList<>(tokens.values());
        records.sort(Comparator.comparing(TokenRecord::createdAt).reversed());
        return List.copyOf(records);
    }

    private boolean purgeExpired() {
        Instant now = Instant.now();
        return tokens.values().removeIf(record -> record.expiredAt(now));
    }

    private void load() {
        if (!Files.isRegularFile(file)) {
            return;
        }
        try {
            StoredTokens stored = objectMapper.readValue(file, StoredTokens.class);
            if (stored == null || stored.tokens() == null) {
                return;
            }
            for (TokenRecord record : stored.tokens()) {
                if (record != null && record.id() != null && record.kind() != null) {
                    tokens.put(record.id(), record);
                }
            }
            if (purgeExpired()) {
                persist();
            }
            log.info("已加载 {} 条访问令牌记录: {}", tokens.size(), file);
        } catch (Exception e) {
            log.warn("访问令牌文件不可读，从空表开始（旧令牌全部失效）: {} ({})", file, e.toString());
        }
    }

    private void persist() {
        Path temporary = null;
        try {
            Files.createDirectories(file.getParent());
            temporary = Files.createTempFile(file.getParent(), "auth-tokens", ".json.tmp");
            objectMapper.writeValue(temporary, new StoredTokens(1, List.copyOf(tokens.values())));
            try {
                Files.move(temporary, file, StandardCopyOption.REPLACE_EXISTING,
                        StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(temporary, file, StandardCopyOption.REPLACE_EXISTING);
            }
            temporary = null;
        } catch (Exception e) {
            log.warn("保存访问令牌记录失败（本次运行内仍有效）: {} ({})", file, e.toString());
        } finally {
            if (temporary != null) {
                try {
                    Files.deleteIfExists(temporary);
                } catch (Exception e) {
                    log.debug("清理令牌临时文件失败: {}", temporary, e);
                }
            }
        }
    }

    /**
     * 文件格式：带版本号，便于以后迁移。
     *
     * @param version 格式版本
     * @param tokens  记录
     */
    record StoredTokens(int version, List<TokenRecord> tokens) {
    }
}
