package com.smallrag.ragmcp.rag.graph;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * 跨文档链接解析：把片段中的相对/绝对目标解析为已归档文档的 doc_id。
 *
 * <p>解析规则（Obsidian 语义）：
 * <ol>
 *   <li>目标本身就是绝对路径且命中某个文档的 {@code source_path} → 命中；</li>
 *   <li>否则以<b>当前文档所在目录</b>为基准解析相对路径 → 命中；</li>
 *   <li>否则按后缀匹配（{@code /<target>} 或等于 target）查找：命中 1 个 → 唯一命中；命中 ≥2 → <em>ambiguous</em>（附候选 doc_id）；</li>
 *   <li>零命中 → 不产生边。</li>
 * </ol>
 *
 * @author zjk
 */
public final class LinkResolver {

    /** 解析结果：目标命中的文档 id；ambiguous 表示有多个候选。 */
    public record Result(List<String> docIds, boolean ambiguous) {

        static Result single(String docId) {
            return new Result(List.of(docId), false);
        }

        /** @return 是否有任意命中 */
        public boolean found() {
            return docIds != null && !docIds.isEmpty();
        }
    }

    private LinkResolver() {
    }

    /**
     * @param target            片段中的链接目标（已去除锚点/查询参数、URL decode）
     * @param currentSourcePath 当前文档的归档路径（可能为 null：rag_ingest 文档无路径）
     * @param docIdByPath      归档文档的 source_path（POSIX 规范化后）→ doc_id
     */
    public static Result resolve(String target, String currentSourcePath,
            Map<String, String> docIdByPath) {
        String normalizedTarget = normalize(toPosix(target));
        if (normalizedTarget.isBlank()) {
            return new Result(List.of(), false);
        }
        // 1) 绝对路径直接命中
        String exact = lookupByPath(docIdByPath, normalizedTarget);
        if (exact != null) {
            return Result.single(exact);
        }
        // 2) 以当前文档所在目录为基准解析相对路径：先拼原始目标再统一归一化，
        //    预归一化会吞掉 ../ 的上跳语义（normalize 对孤立 .. 是丢弃）。
        //    绝对目标只走上一步的精确匹配与后面的后缀匹配，不得退化为“当前目录 + 目标”。
        if (!normalizedTarget.startsWith("/")
                && currentSourcePath != null && !currentSourcePath.isBlank()) {
            // docIdByPath 的 key 已 POSIX 规范化：当前路径也必须同口径，
            // 否则反斜杠路径的父目录会被算成空串
            String current = normalize(toPosix(currentSourcePath));
            String fromCurrentDir = lookupByPath(docIdByPath, join(parentOf(current), target));
            if (fromCurrentDir != null) {
                return Result.single(fromCurrentDir);
            }
        }
        // 3) 后缀匹配（按 "/" + target 结尾）
        String suffix = "/" + normalizedTarget;
        List<String> suffixMatches = docIdByPath.keySet().stream()
                .filter(path -> path.endsWith(suffix) || path.equals(normalizedTarget))
                .map(docIdByPath::get)
                .distinct()
                .toList();
        if (suffixMatches.size() == 1) {
            return Result.single(suffixMatches.get(0));
        }
        if (suffixMatches.size() > 1) {
            return new Result(suffixMatches, true);
        }
        return new Result(List.of(), false);
    }

    private static String lookupByPath(Map<String, String> docIdByPath, String absolutePath) {
        String normalized = normalize(toPosix(absolutePath));
        return docIdByPath.get(normalized);
    }

    /**
     * 取 POSIX 路径的父目录，纯字符串运算：不解析为 {@link java.nio.file.Path}，
     * 因此用户元数据里的 NUL 等非法字符不会抛 {@code InvalidPathException} 中断整个图构建。
     */
    private static String parentOf(String path) {
        int slash = path.lastIndexOf('/');
        if (slash < 0) {
            return "";
        }
        return slash == 0 ? "/" : path.substring(0, slash);
    }

    /** POSIX 化并折叠多余分隔符。 */
    public static String toPosix(String path) {
        if (path == null) {
            return "";
        }
        String posix = path.replace('\\', '/');
        while (posix.contains("//")) {
            posix = posix.replace("//", "/");
        }
        return posix;
    }

    /**
     * 归一化：拆分、去除 . 与 ..、去前导 ./。
     *
     * <p>相对路径越界的 {@code ..} 会被保留（{@code ../../a} 不再静默变成 {@code a}）；
     * 绝对路径的 {@code ..} 在根处钳制，符合 POSIX 语义。
     */
    public static String normalize(String path) {
        String posix = toPosix(path);
        if (posix.isBlank()) {
            return posix;
        }
        boolean absolute = posix.startsWith("/");
        String[] segments = posix.split("/");
        Deque<String> stack = new ArrayDeque<>();
        for (String segment : segments) {
            if (segment.isEmpty() || ".".equals(segment)) {
                continue;
            }
            if ("..".equals(segment)) {
                if (!stack.isEmpty() && !"..".equals(stack.peekLast())) {
                    stack.pollLast();
                } else if (!absolute) {
                    // 相对路径保留上跳：丢弃会把越界链接重解释为基目录内路径
                    stack.addLast("..");
                }
                continue;
            }
            stack.addLast(segment);
        }
        String joined = String.join("/", stack);
        return (absolute ? "/" : "") + joined;
    }

    private static String join(String parent, String child) {
        if (parent == null || parent.isBlank()) {
            return child;
        }
        if (parent.endsWith("/")) {
            return parent + child;
        }
        return parent + "/" + child;
    }
}
