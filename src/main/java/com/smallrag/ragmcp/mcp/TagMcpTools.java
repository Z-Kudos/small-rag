package com.smallrag.ragmcp.mcp;

import com.smallrag.ragmcp.rag.metadata.TagService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.mcp.annotation.McpTool;
import org.springframework.ai.mcp.annotation.McpToolParam;
import tools.jackson.databind.ObjectMapper;

/**
 * 文档分类 / 标签管理 MCP 工具。
 *
 * <p>由 {@code McpServerConfig} 显式注册（与其他 MCP 工具类相同）；
 * 所有异常收敛为 {@code {"error": "..."}}，避免客户端收到协议层异常。
 *
 * <p>标签参数形态与其他工具不同：{@code rag_set_tags} 接收逗号分隔字符串
 * （一次设置/清空），而 {@code rag_search}/{@code rag_query}/{@code rag_chat} 的过滤参数
 * 接收 {@code List<String>}（命中任一）。两者都是既有的 MCP 参数契约，保持不变。
 *
 * @author zjk
 */
@RequiredArgsConstructor
@Slf4j
public class TagMcpTools {

    private final TagService tagService;
    private final ObjectMapper objectMapper;

    /**
     * 设置或清空一篇文档的标签与分类。标签会写入归档元数据并按当前切分签名整篇重切。
     *
     * @param documentId 文档 id（UUID），来自 rag_search / rag_list
     * @param tags       逗号分隔的标签，如 "架构,部署"；传空字符串表示清空标签，null 表示不改动
     * @param category   分类（单值），如 "运维"；传空字符串表示清空分类
     * @return 包含 documentId、chunkCount、parentCount 的 JSON
     */
    @McpTool(name = "rag_set_tags", description = "设置文档的分类与标签（逗号分隔），写入归档后整篇重切，使 rag_search/rag_query 可按 tags/category 过滤")
    public String ragSetTags(
            @McpToolParam(description = "文档 id（UUID），来自 rag_search / rag_list", required = true) String documentId,
            @McpToolParam(description = "逗号分隔的标签，如 '架构,部署'；传空串清空，null 表示不改动", required = false) String tags,
            @McpToolParam(description = "分类（单值），如 '运维'；传空串清空；可为 null 表示不改动", required = false) String category) {
        log.debug("MCP rag_set_tags 调用，documentId={}, tags={}, category={}", documentId, tags, category);
        // 与检索类工具一致：必填 id 在 MCP 边界校验，避免 null 落到 UUID.fromString 变成难读的兜底错误
        String invalidDocumentId = McpToolSupport.requireNonBlank(objectMapper, "documentId", documentId);
        if (invalidDocumentId != null) {
            return invalidDocumentId;
        }
        if (tags == null && category == null) {
            return McpToolSupport.error(objectMapper, "tags 与 category 至少需要一个（均为 null 表示不改动）");
        }
        return McpToolSupport.call(objectMapper, "设置标签",
                () -> McpToolSupport.ingestResult(objectMapper,
                        tagService.setTags(documentId, tags, category)));
    }

    /**
     * 列出知识库中的全部标签与分类及各自文档数（只读取归档摘要，不加载原文）。
     *
     * @return 包含 tags 与 categories 两个计数列表的 JSON
     */
    @McpTool(name = "rag_list_tags", description = "列出知识库全部分类与标签及文档数，供检索过滤前查看可用标签")
    public String ragListTags() {
        log.debug("MCP rag_list_tags 调用");
        return McpToolSupport.call(objectMapper, "查询标签",
                () -> objectMapper.writeValueAsString(tagService.listTags()));
    }
}
