package com.smallrag.ragmcp.mcp;

import com.smallrag.ragmcp.rag.retention.RetentionCleanupService;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

import java.time.Instant;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * @author zjk
 */
class RetentionMcpToolsTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final RetentionCleanupService cleanupService = mock(RetentionCleanupService.class);
    private final RetentionMcpTools tools = new RetentionMcpTools(cleanupService, new ObjectMapper());

    private static RetentionCleanupService.CleanupReport report(boolean dryRun) {
        return new RetentionCleanupService.CleanupReport(
                /* cutoff */ Instant.parse("2026-12-11T00:00:00Z"),
                /* scanned */ 3,
                /* expired */ 1,
                /* deleted */ dryRun ? 0 : 1,
                /* failed */ 0,
                /* dryRun */ dryRun,
                /* skipped */ false,
                /* message */ "ok");
    }

    @Test
    void cleanupDefaultsToPreviewWhenDryRunUnspecified() {
        when(cleanupService.cleanup(true, null)).thenReturn(report(true));

        assertThat(tools.ragCleanupExpired(null, null, null)).contains("\"dryRun\":true");
        verify(cleanupService).cleanup(true, null);
    }

    @Test
    void realDeleteWithoutConfirmIsRejected() {
        assertThat(tools.ragCleanupExpired(false, null, null)).contains("confirm=true");
        verifyNoInteractions(cleanupService);
    }

    @Test
    void realDeleteWithConfirmPasses() {
        when(cleanupService.cleanup(false, null)).thenReturn(report(false));

        assertThat(tools.ragCleanupExpired(false, null, true)).contains("\"dryRun\":false");
        verify(cleanupService).cleanup(false, null);
    }

    @Test
    void ttlOverrideIsPassedThroughAndNonPositiveMeansConfigValue() {
        when(cleanupService.cleanup(true, 5L)).thenReturn(report(true));
        when(cleanupService.cleanup(true, null)).thenReturn(report(true));

        tools.ragCleanupExpired(null, 5, null);
        tools.ragCleanupExpired(null, 0, null);
        tools.ragCleanupExpired(null, -1, null);

        verify(cleanupService).cleanup(true, 5L);
        verify(cleanupService, times(2)).cleanup(true, null);
    }

    @Test
    void retentionStatusDelegatesToService() throws Exception {
        when(cleanupService.status()).thenReturn(Map.of(
                "enabled", true, "ttlSeconds", 3600L, "maxDocumentsPerRun", 5));

        String json = tools.ragRetentionStatus();

        assertThat(json).contains("\"enabled\":true");
        // 数值断言走 JSON 字段：contains("\"ttlSeconds\":3600") 对 36000 也成立
        assertThat(MAPPER.readTree(json).path("ttlSeconds").longValue()).isEqualTo(3600L);
        assertThat(MAPPER.readTree(json).path("maxDocumentsPerRun").intValue()).isEqualTo(5);
        verify(cleanupService).status();
    }

    @Test
    void cleanupFailureConvergesToErrorJson() {
        when(cleanupService.cleanup(true, null))
                .thenThrow(new RuntimeException("归档不可读", new IllegalStateException("io error")));

        assertThat(tools.ragCleanupExpired(null, null, null))
                .contains("\"error\"")
                .contains("清理失败")
                .contains("io error");
    }
}
