package com.smallrag.ragmcp.rag.chunking;

/**
 * 文本截断工具：只在码点边界截断，避免留下未配对的代理字符。
 *
 * <p>未配对代理会让 MCP JSON 序列化失败或被替换成乱码，图节点 label、
 * 编辑回执与对话历史截断都依赖这里的同一套边界判断。
 *
 * @author zjk
 */
public final class TextTruncation {

    private TextTruncation() {
    }

    /**
     * 截取前 {@code max} 个 UTF-16 单元；若边界落在代理对中间则回退一位。
     *
     * @param text 原文本
     * @param max  最大 UTF-16 单元数
     * @return 截断后的文本；原文本不超长时原样返回
     */
    public static String atCodePoint(String text, int max) {
        if (text == null || text.length() <= max) {
            return text;
        }
        int end = Math.max(0, max);
        if (end > 0 && end < text.length()
                && Character.isLowSurrogate(text.charAt(end))
                && Character.isHighSurrogate(text.charAt(end - 1))) {
            end--;
        }
        return text.substring(0, end);
    }
}
