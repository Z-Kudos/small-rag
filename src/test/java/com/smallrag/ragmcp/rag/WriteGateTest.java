package com.smallrag.ragmcp.rag;

import org.junit.jupiter.api.Test;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * {@link WriteGate} 的门控语义：空闲获取、他线程持锁拒绝、嵌套复用。
 *
 * @author zjk
 */
class WriteGateTest {

    private final IndexActivityGuard guard = new IndexActivityGuard();
    private final WriteGate gate = new WriteGate(guard);

    @Test
    void acquireWhenFreeHoldsLeaseUntilReleased() {
        IndexActivityGuard.Lease lease = gate.acquire("ingest");

        assertThat(lease).isNotNull();
        assertThat(guard.isHeldByCurrentThread()).isTrue();
        assertThat(guard.owner()).contains("service-write:ingest");

        gate.release(lease);

        assertThat(guard.isHeldByCurrentThread()).isFalse();
        assertThat(guard.owner()).isEmpty();
    }

    @Test
    void acquireRejectedWhenAnotherThreadHoldsLease() throws Exception {
        IndexActivityGuard.Lease lease = acquireOnAnotherThread(guard, IndexActivityGuard.reindex("task-1"));

        try {
            assertThatThrownBy(() -> gate.acquire("ingest"))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessage("索引活动进行中（reindex:task-1），请稍后重试");
        } finally {
            guard.release(lease);
        }
    }

    @Test
    void nestedAcquireReusesOuterLeaseWithoutReleasingIt() {
        IndexActivityGuard.Lease outer =
                guard.tryAcquire(IndexActivityGuard.reindex("task-1")).orElseThrow();

        try {
            IndexActivityGuard.Lease nested = gate.acquire("ingest");

            assertThat(nested).isNull();
            gate.release(nested);
            assertThat(guard.isHeldByCurrentThread()).isTrue();
            assertThat(guard.owner()).contains(IndexActivityGuard.reindex("task-1"));
        } finally {
            guard.release(outer);
        }
    }

    private static IndexActivityGuard.Lease acquireOnAnotherThread(
            IndexActivityGuard guard, String label) throws Exception {
        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            return executor.submit(() -> guard.tryAcquire(label).orElseThrow())
                    .get(5, TimeUnit.SECONDS);
        } finally {
            executor.shutdownNow();
        }
    }
}
