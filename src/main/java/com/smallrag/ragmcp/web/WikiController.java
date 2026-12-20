package com.smallrag.ragmcp.web;

import com.smallrag.ragmcp.rag.wiki.WikiService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Wiki 页面接口：归档知识库的目录、详情与元数据搜索。
 *
 * @author zjk
 */
@RestController
@RequestMapping("/api/wiki")
public class WikiController {

    private final WikiService wikiService;

    /**
     * @param wikiService Wiki 页面服务
     */
    public WikiController(WikiService wikiService) {
        this.wikiService = wikiService;
    }

    /**
     * 分页列出页面。
     *
     * @param q      标题/标签/分类/来源过滤
     * @param limit  每页数量
     * @param offset 偏移
     * @return 分页结果
     */
    @GetMapping("/pages")
    public WikiService.WikiPage pages(@RequestParam(name = "q", required = false) String q,
            @RequestParam(name = "limit", required = false) Integer limit,
            @RequestParam(name = "offset", required = false) Integer offset) {
        return wikiService.list(q, limit, offset);
    }

    /**
     * 读取单个页面（Markdown 原文）。
     *
     * @param documentId 文档 id
     * @return 页面详情
     */
    @GetMapping("/pages/{documentId}")
    public WikiService.WikiPageDetail page(@PathVariable("documentId") String documentId) {
        return wikiService.page(documentId);
    }
}
