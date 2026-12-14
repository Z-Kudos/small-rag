package com.smallrag.ragmcp.config;

import com.openai.core.Timeout;
import org.junit.jupiter.api.Test;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@link OpenAiHttpTimeouts}：Chat 与 Embedding 共用的超时形状与 1 秒下限。
 *
 * @author zjk
 */
class OpenAiHttpTimeoutsTest {

    @Test
    void buildsSharedTimeoutShape() {
        Timeout timeout = OpenAiHttpTimeouts.of(2_000, 3_000);

        assertThat(timeout.connect()).isEqualTo(Duration.ofSeconds(2));
        assertThat(timeout.read()).isEqualTo(Duration.ofSeconds(3));
        // write 跟随 read，request 为 read + connect
        assertThat(timeout.write()).isEqualTo(Duration.ofSeconds(3));
        assertThat(timeout.request()).isEqualTo(Duration.ofSeconds(5));
    }

    @Test
    void clampsEachDurationToAtLeastOneSecond() {
        Timeout timeout = OpenAiHttpTimeouts.of(0, -5);

        assertThat(timeout.connect()).isEqualTo(Duration.ofSeconds(1));
        assertThat(timeout.read()).isEqualTo(Duration.ofSeconds(1));
        assertThat(timeout.request()).isEqualTo(Duration.ofSeconds(2));
    }
}
