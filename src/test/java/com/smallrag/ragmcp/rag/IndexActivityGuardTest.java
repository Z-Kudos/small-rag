package com.smallrag.ragmcp.rag;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class IndexActivityGuardTest {

    private final IndexActivityGuard guard = new IndexActivityGuard();

    @Test
    void onlyOneActivityCanHoldTheLock() {
        assertThat(guard.tryAcquire(IndexActivityGuard.SOURCES)).isTrue();
        assertThat(guard.tryAcquire(IndexActivityGuard.reindex("task-1"))).isFalse();
        assertThat(guard.owner()).contains(IndexActivityGuard.SOURCES);
    }

    @Test
    void releaseAllowsAnotherActivity() {
        assertThat(guard.tryAcquire(IndexActivityGuard.SOURCES)).isTrue();

        guard.release(IndexActivityGuard.SOURCES);

        assertThat(guard.owner()).isEmpty();
        assertThat(guard.tryAcquire(IndexActivityGuard.reindex("task-1"))).isTrue();
        assertThat(guard.isHeldBy(IndexActivityGuard.reindex("task-1"))).isTrue();
        assertThat(guard.owner()).contains(IndexActivityGuard.reindex("task-1"));
    }

    @Test
    void nonOwnerReleaseIsIgnored() {
        assertThat(guard.tryAcquire(IndexActivityGuard.SOURCES)).isTrue();

        guard.release(IndexActivityGuard.reindex("task-1"));

        assertThat(guard.owner()).contains(IndexActivityGuard.SOURCES);
    }

    @Test
    void blankLabelIsRejected() {
        assertThat(guard.tryAcquire(" ")).isFalse();
        assertThat(guard.tryAcquire(null)).isFalse();
        assertThat(guard.owner()).isEmpty();
    }

    @Test
    void isHeldByComparesLabel() {
        assertThat(guard.tryAcquire(IndexActivityGuard.SOURCES)).isTrue();

        assertThat(guard.isHeldBy(IndexActivityGuard.SOURCES)).isTrue();
        assertThat(guard.isHeldBy(IndexActivityGuard.reindex("task-1"))).isFalse();
    }

    @Test
    void isHeldByNullNeverMatches() {
        assertThat(guard.isHeldBy(null)).isFalse();
        assertThat(guard.tryAcquire(IndexActivityGuard.SOURCES)).isTrue();
        assertThat(guard.isHeldBy(null)).isFalse();
    }

    @Test
    void heldByCurrentThreadOnlyForOwningThread() throws InterruptedException {
        Thread other = new Thread(() -> guard.tryAcquire(IndexActivityGuard.SOURCES));
        other.start();
        other.join();

        assertThat(guard.owner()).contains(IndexActivityGuard.SOURCES);
        assertThat(guard.heldByCurrentThread()).isFalse();

        guard.release(IndexActivityGuard.SOURCES);
        assertThat(guard.tryAcquire(IndexActivityGuard.reindex("task-1"))).isTrue();
        assertThat(guard.heldByCurrentThread()).isTrue();

        guard.release(IndexActivityGuard.reindex("task-1"));
        assertThat(guard.heldByCurrentThread()).isFalse();
    }
}
