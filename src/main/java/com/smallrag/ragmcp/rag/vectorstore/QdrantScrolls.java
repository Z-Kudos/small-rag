package com.smallrag.ragmcp.rag.vectorstore;

import io.qdrant.client.grpc.Common.PointId;
import io.qdrant.client.grpc.Points.ScrollPoints;
import io.qdrant.client.grpc.Points.ScrollResponse;

import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeoutException;
import java.util.function.Consumer;

/**
 * Qdrant scroll 分页的统一循环：逐页拉取并消费，用已见 offset 集合防环。
 *
 * <p>只比较“下一页 offset == 本页 offset”不够：A→B→A 的两节点环每页都成功，
 * 永远不会出现重复的相邻页，但会永久循环。记录所有已见 offset 后两种环都能终止。
 * 重复 offset 时立即停止，已消费的页由调用方决定是可用的部分结果还是错误。
 *
 * @author zjk
 */
public final class QdrantScrolls {

    /**
     * scroll 单页条数：分页 helper 逐页消费，页大小只影响请求次数，
     * 所有 Qdrant 调用方共用同一取值。
     */
    public static final int DEFAULT_PAGE_SIZE = 256;

    /** 执行单页请求；调用方决定超时、取消与异常包装。 */
    @FunctionalInterface
    public interface PageFetcher {
        ScrollResponse fetch(ScrollPoints request)
                throws InterruptedException, ExecutionException, TimeoutException;
    }

    private QdrantScrolls() {
    }

    /**
     * 从 {@code baseRequest}（不得带 offset）开始逐页 scroll。
     *
     * @param baseRequest  不含 offset 的请求模板；每页基于它设置下一页 offset
     * @param pageFetcher  单页请求执行器
     * @param pageConsumer 每页结果消费者
     * @return true 表示正常枚举完；false 表示检测到重复 offset（分页循环）并已停止
     */
    public static boolean paginate(ScrollPoints baseRequest, PageFetcher pageFetcher,
            Consumer<ScrollResponse> pageConsumer)
            throws InterruptedException, ExecutionException, TimeoutException {
        Set<PointId> seenOffsets = new HashSet<>();
        PointId offset = null;
        while (true) {
            ScrollPoints.Builder request = baseRequest.toBuilder();
            if (offset != null) {
                request.setOffset(offset);
            }
            ScrollResponse response = pageFetcher.fetch(request.build());
            pageConsumer.accept(response);
            PointId next = response.hasNextPageOffset() ? response.getNextPageOffset() : null;
            if (next == null) {
                return true;
            }
            if (!seenOffsets.add(next)) {
                return false;
            }
            offset = next;
        }
    }
}
