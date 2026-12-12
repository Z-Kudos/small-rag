package com.smallrag.ragmcp.rag;

import com.smallrag.ragmcp.rag.IndexActivityGuard.Lease;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class IndexActivityGuardTest {

    private final IndexActivityGuard guard = new IndexActivityGuard();

    @Test
    void onlyOneActivityCanHoldTheLock() {
        assertThat(guard.tryAcquire(IndexActivityGuard.SOURCES)).isPresent();
        assertThat(guard.tryAcquire(IndexActivityGuard.reindex("task-1"))).isEmpty();
        assertThat(guard.owner()).contains(IndexActivityGuard.SOURCES);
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
}
