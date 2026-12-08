package com.agentx.ai.core.trace;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Trace 采样与脱敏（T2.6）单元测试。
 *
 * <p>覆盖三条线上安全/成本相关的语义：</p>
 * <ol>
 *   <li><b>脱敏</b> —— 工具入参/结果、LLM 输入输出中的口令、身份证号、API Key
 *       在落库前被掩码，敏感原文不出现在 trace 表里；</li>
 *   <li><b>采样</b> —— 按比例丢弃常规 span，控制 trace 表体积与写库开销；</li>
 *   <li><b>失败永不丢弃</b> —— 失败的 span 是排查问题的唯一线索，
 *       采样策略必须保留它们（除非显式关闭该选项）。</li>
 * </ol>
 */
class TraceSamplingAndSanitizationTest {

    // ==================== 脱敏：键名 ====================

    @Test
    @DisplayName("默认脱敏器：JSON 中的口令字段被掩码")
    void sanitize_passwordKeyMasked() {
        TraceSanitizer sanitizer = new TraceSanitizer.Default();

        String result = sanitizer.sanitize("{\"username\":\"alice\",\"password\":\"p@ssw0rd\"}");

        assertFalse(result.contains("p@ssw0rd"), "口令原文不应残留，实际=" + result);
        assertTrue(result.contains("alice"), "非敏感字段应保留");
    }

    @Test
    @DisplayName("默认脱敏器：常见敏感键名全部命中（大小写不敏感、含子串）")
    void sanitize_variousSensitiveKeysMasked() {
        TraceSanitizer sanitizer = new TraceSanitizer.Default();

        assertFalse(sanitizer.sanitize("{\"api_key\":\"AKIAIOSFODNN7EXAMPLE\"}").contains("AKIAIOSFODNN7EXAMPLE"));
        assertFalse(sanitizer.sanitize("{\"token\":\"abc123xyz\"}").contains("abc123xyz"));
        assertFalse(sanitizer.sanitize("{\"authorization\":\"secret-value\"}").contains("secret-value"));
        assertFalse(sanitizer.sanitize("{\"userPassword\":\"hunter2\"}").contains("hunter2"),
                "子串形式（userPassword）也应命中");
        assertFalse(sanitizer.sanitize("{\"API_SECRET\":\"xxx\"}").contains("xxx"),
                "大写形式（API_SECRET）也应命中");
    }

    @Test
    @DisplayName("默认脱敏器：非敏感键名不受影响")
    void sanitizer_nonSensitiveKeysUntouched() {
        TraceSanitizer sanitizer = new TraceSanitizer.Default();

        String result = sanitizer.sanitize("{\"filePath\":\"/tmp/report.txt\",\"count\":42}");

        assertTrue(result.contains("/tmp/report.txt"));
        assertTrue(result.contains("42"));
    }

    // ==================== 脱敏：值侧正则 ====================

    @Test
    @DisplayName("默认脱敏器：邮箱被掩码")
    void sanitize_emailMasked() {
        TraceSanitizer sanitizer = new TraceSanitizer.Default();

        String result = sanitizer.sanitize("联系 alice@example.com 获取结果");

        assertFalse(result.contains("alice@example.com"), "邮箱原文不应残留，实际=" + result);
    }

    @Test
    @DisplayName("默认脱敏器：手机号被掩码")
    void sanitize_phoneMasked() {
        TraceSanitizer sanitizer = new TraceSanitizer.Default();

        String result = sanitizer.sanitize("用户手机号 13812345678");

        assertFalse(result.contains("13812345678"), "手机号原文不应残留，实际=" + result);
    }

    @Test
    @DisplayName("默认脱敏器：18 位身份证号被掩码")
    void sanitize_idCardMasked() {
        TraceSanitizer sanitizer = new TraceSanitizer.Default();

        String result = sanitizer.sanitize("身份证 110101199001011234");

        assertFalse(result.contains("110101199001011234"), "身份证原文不应残留，实际=" + result);
    }

    @Test
    @DisplayName("默认脱敏器：Bearer Token 被掩码")
    void sanitize_bearerTokenMasked() {
        TraceSanitizer sanitizer = new TraceSanitizer.Default();

        String result = sanitizer.sanitize("Authorization: Bearer eyJhbGciOiJIUzI1NiJ9.abc");

        assertFalse(result.contains("eyJhbGciOiJIUzI1NiJ9"), "Bearer Token 原文不应残留，实际=" + result);
    }

    @Test
    @DisplayName("默认脱敏器：数据库连接串中的密码被掩码（保留连接串结构）")
    void sanitize_jdbcPasswordMasked() {
        TraceSanitizer sanitizer = new TraceSanitizer.Default();

        String result = sanitizer.sanitize("jdbc:mysql://localhost:3306/db?user=root&password=rootpw");

        assertFalse(result.contains("rootpw"), "连接串密码不应残留，实际=" + result);
        assertTrue(result.contains("jdbc:mysql://"), "连接串结构应保留");
    }

    @Test
    @DisplayName("脱敏器：null / 空串安全")
    void sanitize_nullAndEmptySafe() {
        TraceSanitizer sanitizer = new TraceSanitizer.Default();

        assertNull(sanitizer.sanitize(null));
        assertEquals("", sanitizer.sanitize(""));
    }

    @Test
    @DisplayName("DISABLED 脱敏器：原文原样返回")
    void sanitize_disabledReturnsOriginal() {
        String original = "{\"password\":\"secret\"}";

        assertEquals(original, TraceSanitizer.DISABLED.sanitize(original));
        assertFalse(TraceSanitizer.DISABLED.enabled());
    }

    // ==================== 脱敏：接入 TraceManager ====================

    @Test
    @DisplayName("TraceManager：工具入参与结果落库前被脱敏")
    void traceManager_toolSpanSanitizedBeforeWrite() {
        RecordingTraceStore store = new RecordingTraceStore();
        TraceManager manager = new TraceManager(store, 1L, "conv-1", "u1", "master", null,
                new TraceSanitizer.Default(), TraceSamplingPolicy.ALL);

        manager.traceTool(1, "login", "tc-1",
                "{\"username\":\"bob\",\"password\":\"hunter2\"}",
                "{\"token\":\"tok-secret\"}",
                true, 10L, null);

        assertEquals(1, store.toolCount());
        assertFalse(store.lastToolArguments().contains("hunter2"), "工具入参中的口令不应落库");
        assertFalse(store.lastToolResult().contains("tok-secret"), "工具结果中的 token 不应落库");
    }

    @Test
    @DisplayName("TraceManager：LLM 输入输出落库前被脱敏")
    void traceManager_llmSpanSanitizedBeforeWrite() {
        RecordingTraceStore store = new RecordingTraceStore();
        TraceManager manager = new TraceManager(store, 1L, "conv-1", "u1", "master", null,
                new TraceSanitizer.Default(), TraceSamplingPolicy.ALL);

        manager.trace(1, "{\"prompt\":\"my password is hunter2\"}",
                "{\"answer\":\"call 13812345678\"}", "thinking",
                10, 20, 30L);

        assertEquals(1, store.llmCount());
        assertFalse(store.lastLlmInput().contains("hunter2"));
        assertFalse(store.lastLlmOutput().contains("13812345678"));
    }

    @Test
    @DisplayName("TraceManager：未配置脱敏器时原文落库（默认行为不变）")
    void traceManager_noSanitizerKeepsOriginal() {
        RecordingTraceStore store = new RecordingTraceStore();
        TraceManager manager = new TraceManager(store, 1L, "conv-1", "u1", "master", null);

        manager.traceTool(1, "login", "tc-1", "{\"password\":\"hunter2\"}", "{}", true, 10L, null);

        assertTrue(store.lastToolArguments().contains("hunter2"),
                "默认不脱敏，内容应原样落库");
    }

    @Test
    @DisplayName("TraceManager：脱敏器抛异常时不写原文，写占位符")
    void traceManager_sanitizerFailureDoesNotLeakOriginal() {
        TraceSanitizer exploding = new TraceSanitizer() {
            @Override
            public String sanitize(String value) {
                throw new IllegalStateException("脱敏器故障");
            }
        };
        RecordingTraceStore store = new RecordingTraceStore();
        TraceManager manager = new TraceManager(store, 1L, "conv-1", "u1", "master", null,
                exploding, TraceSamplingPolicy.ALL);

        manager.traceTool(1, "login", "tc-1", "{\"password\":\"hunter2\"}", "{}", true, 10L, null);

        assertEquals(1, store.toolCount());
        assertFalse(store.lastToolArguments().contains("hunter2"),
                "脱敏故障时绝不能把原文写回去");
        assertTrue(store.lastToolArguments().contains("sanitize-failed"));
    }

    // ==================== 采样 ====================

    @Test
    @DisplayName("默认策略全量采样：所有 span 都落库")
    void sampling_all_samplingKeepsEverything() {
        TraceSamplingPolicy policy = TraceSamplingPolicy.ALL;

        assertTrue(policy.sampleAll());
        assertTrue(policy.shouldSample(true, "conv-1"));
        assertTrue(policy.shouldSample(false, "conv-1"));
        assertTrue(policy.shouldSample(true, null));
        assertEquals(1.0d, policy.rate());
    }

    @Test
    @DisplayName("采样率 0：成功 span 全部丢弃，失败 span 仍保留")
    void sampling_zeroRate_dropsSuccessKeepsFailure() {
        TraceSamplingPolicy policy = TraceSamplingPolicy.builder().rate(0.0d).build();

        assertFalse(policy.shouldSample(true, "conv-1"), "成功 span 应被丢弃");
        assertTrue(policy.shouldSample(false, "conv-1"), "失败 span 必须保留");
    }

    @Test
    @DisplayName("采样率 0 且显式关闭保留失败：失败 span 也被丢弃")
    void sampling_zeroRateWithoutFailureRetention_dropsEverything() {
        TraceSamplingPolicy policy = TraceSamplingPolicy.builder()
                .rate(0.0d)
                .sampleFailures(false)
                .build();

        assertFalse(policy.shouldSample(true, "conv-1"));
        assertFalse(policy.shouldSample(false, "conv-1"));
    }

    @Test
    @DisplayName("采样率 0.5：成功 span 大约一半被保留")
    void sampling_halfRate_roughlyHalfSampled() {
        TraceSamplingPolicy policy = TraceSamplingPolicy.builder().rate(0.5d).build();

        int sampled = 0;
        int total = 2000;
        for (int i = 0; i < total; i++) {
            if (policy.shouldSample(true, "conv-1")) {
                sampled++;
            }
        }
        // 允许随机波动，但偏差不能太大
        assertTrue(sampled > total * 0.4 && sampled < total * 0.6,
                "采样率应接近 0.5，实际=" + sampled + "/" + total);
    }

    @Test
    @DisplayName("强制全量会话：名单内的会话始终被采样")
    void sampling_alwaysSampleConversation_alwaysRecorded() {
        TraceSamplingPolicy policy = TraceSamplingPolicy.builder()
                .rate(0.0d)
                .alwaysSampleConversation("conv-important")
                .build();

        assertTrue(policy.shouldSample(true, "conv-important"), "名单内会话应始终记录");
        assertFalse(policy.shouldSample(true, "conv-other"), "名单外会话应遵循采样率");
    }

    @Test
    @DisplayName("TraceManager：采样命中的 span 落库，未命中的被跳过")
    void traceManager_samplingControlsWrite() {
        RecordingTraceStore store = new RecordingTraceStore();
        TraceSamplingPolicy policy = TraceSamplingPolicy.builder().rate(0.0d).build();
        TraceManager manager = new TraceManager(store, 1L, "conv-1", "u1", "master", null,
                TraceSanitizer.DISABLED, policy);

        manager.trace(1, "input", "output", null, 1, 1, 1L);
        assertEquals(0, store.llmCount(), "成功 span 应被采样丢弃");
        assertEquals(1L, manager.skippedSpanCount());

        manager.traceError(1, "input", 1L, "boom");
        assertEquals(1, store.llmCount(), "失败 span 必须保留");
        assertEquals(1L, manager.skippedSpanCount(), "失败 span 不计入丢弃数");
    }

    @Test
    @DisplayName("TraceManager：压缩未发生（失败终态）永不被采样丢弃")
    void traceManager_compactionSkippedNeverDropped() {
        RecordingTraceStore store = new RecordingTraceStore();
        TraceSamplingPolicy policy = TraceSamplingPolicy.builder().rate(0.0d).build();
        TraceManager manager = new TraceManager(store, 1L, "conv-1", "u1", "master", null,
                TraceSanitizer.DISABLED, policy);

        manager.traceCompactionSkipped(1, "ALL_FAILED", "所有策略失败", "{}", 1L);

        assertEquals(1, store.skippedCount(), "压缩失败信号必须落库");
    }

    // ==================== 辅助 ====================

    /**
     * 记录型 {@link TraceStore} —— 覆写写库方法拦截数据做断言，不引入真实数据库依赖。
     */
    private static class RecordingTraceStore extends TraceStore {

        private final AtomicInteger llm = new AtomicInteger();
        private final AtomicInteger tool = new AtomicInteger();
        private final AtomicInteger skipped = new AtomicInteger();
        private final List<String> toolArgumentHistory = new ArrayList<>();
        private volatile String lastLlmInput;
        private volatile String lastLlmOutput;
        private volatile String lastToolArguments;
        private volatile String lastToolResult;

        RecordingTraceStore() {
            super(null);
        }

        @Override
        public void save(long sessionId, String conversationId, String userId, String agentKey,
                         String parentToolCallId, int round,
                         String inputData, String outputData, String think,
                         int promptTokens, int completionTokens,
                         long durationMs, boolean success, String errorMessage, LocalDateTime eventTime,
                         Long compactId) {
            llm.incrementAndGet();
            lastLlmInput = inputData;
            lastLlmOutput = outputData;
        }

        @Override
        public void saveTool(long sessionId, String conversationId, String userId, String agentKey,
                             String parentToolCallId, int round,
                             String toolName, String toolCallId,
                             String arguments, String result,
                             boolean success, long durationMs, String errorMessage, LocalDateTime eventTime) {
            tool.incrementAndGet();
            lastToolArguments = arguments;
            lastToolResult = result;
            toolArgumentHistory.add(arguments);
        }

        @Override
        public void saveCompactionSkipped(long sessionId, String conversationId, String userId,
                                          String agentKey, String parentToolCallId, int round,
                                          String strategy, String reason, String detailJson,
                                          long durationMs, LocalDateTime eventTime) {
            skipped.incrementAndGet();
        }

        int llmCount() {
            return llm.get();
        }

        int toolCount() {
            return tool.get();
        }

        int skippedCount() {
            return skipped.get();
        }

        String lastLlmInput() {
            return lastLlmInput;
        }

        String lastLlmOutput() {
            return lastLlmOutput;
        }

        String lastToolArguments() {
            return lastToolArguments;
        }

        String lastToolResult() {
            return lastToolResult;
        }
    }

    @Test
    @DisplayName("RecordingTraceStore 的历史列表可用于断言多次写入")
    void recordingStore_keepsHistory() {
        RecordingTraceStore store = new RecordingTraceStore();
        store.saveTool(1L, "c", "u", "master", null, 1, "t", "tc", "a1", "r", true, 1L, null, LocalDateTime.now());
        store.saveTool(1L, "c", "u", "master", null, 2, "t", "tc2", "a2", "r", true, 1L, null, LocalDateTime.now());

        assertEquals(2, store.toolCount());
        assertNotNull(store.toolArgumentHistory);
        assertEquals(2, store.toolArgumentHistory.size());
    }
}
