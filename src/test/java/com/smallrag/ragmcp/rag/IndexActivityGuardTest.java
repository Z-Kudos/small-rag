package com.smallrag.ragmcp.rag;

import com.smallrag.ragmcp.rag.IndexActivityGuard.Lease;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class IndexActivityGuardTest {

    private final IndexActivityGuard guard = new IndexActivityGuard();

    @Test
    void onlyOneActivityCanHoldTheLock() {
        Lease lease = guard.tryAcquire(IndexActivityGuard.SOURCES).orElseThrow();
        try {
            assertThat(guard.tryAcquire(IndexActivityGuard.reindex("task-1"))).isEmpty();
            assertThat(guard.owner()).contains(IndexActivityGuard.SOURCES);
        } finally {
            guard.release(lease);
        }
    }

    @Test
    void releaseAllowsAnotherActivity() {
        Lease lease = guard.tryAcquire(IndexActivityGuard.SOURCES).orElseThrow();

        assertThat(guard.release(lease)).isTrue();

        assertThat(guard.owner()).isEmpty();
        Lease next = guard.tryAcquire(IndexActivityGuard.reindex("task-1")).orElseThrow();
        assertThat(guard.isHeldBy(IndexActivityGuard.reindex("task-1"))).isTrue();
        assertThat(guard.owner()).contains(IndexActivityGuard.reindex("task-1"));
        assertThat(guard.release(next)).isTrue();
    }

    @Test
    void nonOwnerReleaseIsIgnored() {
        Lease held = guard.tryAcquire(IndexActivityGuard.SOURCES).orElseThrow();
        IndexActivityGuard other = new IndexActivityGuard();
        Lease foreign = other.tryAcquire(IndexActivityGuard.reindex("task-1")).orElseThrow();

        assertThat(guard.release(foreign)).isFalse();

        assertThat(guard.owner()).contains(IndexActivityGuard.SOURCES);
        guard.release(held);
    }

    @Test
    void staleLeaseCannotReleaseNewHolder() {
        Lease stale = guard.tryAcquire(IndexActivityGuard.SOURCES).orElseThrow();
        assertThat(stale.label()).isEqualTo(IndexActivityGuard.SOURCES);
        assertThat(guard.release(stale)).isTrue();
        Lease fresh = guard.tryAcquire(IndexActivityGuard.SOURCES).orElseThrow();

        // 同名标签的旧租约不得释放新持有者（ABA）
        assertThat(guard.release(stale)).isFalse();

        assertThat(guard.isHeldBy(IndexActivityGuard.SOURCES)).isTrue();
        assertThat(guard.owner()).contains(IndexActivityGuard.SOURCES);
        assertThat(guard.release(fresh)).isTrue();
        assertThat(guard.owner()).isEmpty();
    }

    @Test
    void releaseReturnsFalseForForeignLease() {
        IndexActivityGuard other = new IndexActivityGuard();
        Lease foreign = other.tryAcquire(IndexActivityGuard.SOURCES).orElseThrow();

        assertThat(guard.release(foreign)).isFalse();
        assertThat(guard.release(null)).isFalse();
        assertThat(guard.owner()).isEmpty();
        assertThat(other.isHeldBy(IndexActivityGuard.SOURCES)).isTrue();
        assertThat(other.release(foreign)).isTrue();
    }

    @Test
    void blankLabelIsRejected() {
        assertThat(guard.tryAcquire(" ")).isEmpty();
        assertThat(guard.tryAcquire(null)).isEmpty();
        assertThat(guard.owner()).isEmpty();
    }

    @Test
    void isHeldByComparesLabel() {
        Lease lease = guard.tryAcquire(IndexActivityGuard.SOURCES).orElseThrow();

        assertThat(guard.isHeldBy(IndexActivityGuard.SOURCES)).isTrue();
        assertThat(guard.isHeldBy(IndexActivityGuard.reindex("task-1"))).isFalse();
        guard.release(lease);
    }

    @Test
    void isHeldByNullNeverMatches() {
        assertThat(guard.isHeldBy(null)).isFalse();
        Lease lease = guard.tryAcquire(IndexActivityGuard.SOURCES).orElseThrow();
        assertThat(guard.isHeldBy(null)).isFalse();
        guard.release(lease);
    }

    @Test
    void acquiredLeaseIsHeldByCurrentThreadUntilReleased() {
        Lease lease = guard.tryAcquire(IndexActivityGuard.SOURCES).orElseThrow();

        assertThat(guard.isHeldByCurrentThread()).isTrue();
        assertThat(guard.release(lease)).isTrue();
        assertThat(guard.isHeldByCurrentThread()).isFalse();
    }

    @Test
    void staleThreadLocalIsClearedWhenLeaseWasForceReleased() throws Exception {
        Lease lease = guard.tryAcquire(IndexActivityGuard.SOURCES).orElseThrow();
        // 看门狗从其它线程强制释放
        Thread watchdog = new Thread(() -> guard.release(lease), "watchdog");
        watchdog.start();
        watchdog.join(5000);

        // 原线程再次释放：锁已不在，本线程不得再被判为持有者
        assertThat(guard.release(lease)).isFalse();
        assertThat(guard.isHeldByCurrentThread()).isFalse();
        assertThat(guard.owner()).isEmpty();

        // 行为断言：同一个 guard 仍可被本线程重新获取并释放（线程登记没有残留成“伪持有”）
        Lease next = guard.tryAcquire(IndexActivityGuard.SOURCES).orElseThrow();
        assertThat(guard.isHeldByCurrentThread()).isTrue();
        assertThat(guard.release(next)).isTrue();
        assertThat(guard.isHeldByCurrentThread()).isFalse();
    }

    @Test
    void transferredLeaseIsOnlyHeldByTheNewThread() throws Exception {
        Lease lease = guard.tryAcquire(IndexActivityGuard.SOURCES).orElseThrow();
        AtomicBoolean workerHeld = new AtomicBoolean();
        AtomicBoolean workerHeldAfterClear = new AtomicBoolean(true);
        AtomicBoolean mainHeldWhileWorkerOwns = new AtomicBoolean(true);
        CountDownLatch transferred = new CountDownLatch(1);
        CountDownLatch resumeWorker = new CountDownLatch(1);

        Thread worker = new Thread(() -> {
            lease.transferToCurrentThread();
            workerHeld.set(guard.isHeldByCurrentThread());
            transferred.countDown();
            try {
                resumeWorker.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            guard.clearCurrentThreadLease();
            workerHeldAfterClear.set(guard.isHeldByCurrentThread());
        }, "lease-worker");
        worker.start();

        assertThat(transferred.await(5, TimeUnit.SECONDS)).isTrue();
        // 原线程的 ThreadLocal 仍指向同一租约，但 ownerThread 已转交，不得再判定为持有
        mainHeldWhileWorkerOwns.set(guard.isHeldByCurrentThread());
        resumeWorker.countDown();
        worker.join(5000);

        assertThat(workerHeld).isTrue();
        assertThat(workerHeldAfterClear).isFalse();
        assertThat(mainHeldWhileWorkerOwns).isFalse();

        // 释放后 ThreadLocal 清空，同一个锁可被重新获取
        assertThat(guard.release(lease)).isTrue();
        assertThat(guard.isHeldByCurrentThread()).isFalse();
        Lease next = guard.tryAcquire(IndexActivityGuard.SOURCES).orElseThrow();
        assertThat(guard.release(next)).isTrue();
    }

    @Test
    void serviceWriteWhenFreeHoldsLeaseUntilReleased() {
        Lease lease = guard.acquireServiceWrite("ingest");

        assertThat(lease).isNotNull();
        assertThat(guard.isHeldByCurrentThread()).isTrue();
        assertThat(guard.owner()).contains("service-write:ingest");

        guard.releaseServiceWrite(lease);

        assertThat(guard.isHeldByCurrentThread()).isFalse();
        assertThat(guard.owner()).isEmpty();
    }

    @Test
    void serviceWriteRejectedWhenAnotherThreadHoldsLease() throws Exception {
        ExecutorService executor = Executors.newSingleThreadExecutor();
        Lease lease;
        try {
            lease = executor.submit(() -> guard.tryAcquire(IndexActivityGuard.reindex("task-1"))
                    .orElseThrow()).get(5, TimeUnit.SECONDS);
        } finally {
            executor.shutdownNow();
        }

        try {
            assertThatThrownBy(() -> guard.acquireServiceWrite("ingest"))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessage("索引活动进行中（reindex:task-1），请稍后重试");
        } finally {
            guard.release(lease);
        }
    }

    @Test
    void nestedServiceWriteReusesOuterLeaseWithoutReleasingIt() {
        Lease outer = guard.tryAcquire(IndexActivityGuard.reindex("task-1")).orElseThrow();

        try {
            Lease nested = guard.acquireServiceWrite("ingest");

            assertThat(nested).isNull();
            guard.releaseServiceWrite(nested);
            assertThat(guard.isHeldByCurrentThread()).isTrue();
            assertThat(guard.owner()).contains(IndexActivityGuard.reindex("task-1"));
        } finally {
            guard.release(outer);
        }
    }

    @Test
    void concurrentTryAcquireLetsExactlyOneThreadWin() throws Exception {
        int threads = 8;
        CyclicBarrier barrier = new CyclicBarrier(threads);
        ExecutorService executor = Executors.newFixedThreadPool(threads);
        List<Lease> acquired = Collections.synchronizedList(new ArrayList<>());
        CountDownLatch done = new CountDownLatch(threads);
        try {
            for (int i = 0; i < threads; i++) {
                int index = i;
                executor.submit(() -> {
                    try {
                        barrier.await(5, TimeUnit.SECONDS);
                        guard.tryAcquire(IndexActivityGuard.reindex("task-" + index))
                                .ifPresent(acquired::add);
                    } catch (Exception e) {
                        throw new IllegalStateException(e);
                    } finally {
                        done.countDown();
                    }
                });
            }
            assertThat(done.await(10, TimeUnit.SECONDS)).isTrue();
        } finally {
            executor.shutdownNow();
        }

        // 核心 CAS 路径：N 个线程同时抢，必须恰好一个成功
        assertThat(acquired).hasSize(1);
        assertThat(guard.owner()).contains(acquired.getFirst().label());
        assertThat(guard.release(acquired.getFirst())).isTrue();
        assertThat(guard.owner()).isEmpty();
    }
}
