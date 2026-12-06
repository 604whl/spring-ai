package com.agentx.ai.core.context;

import com.agentx.ai.core.context.compress.CompactionDecision;
import com.agentx.ai.core.context.compress.CompactionResult;
import com.agentx.ai.core.context.compress.CompressionContext;
import com.agentx.ai.core.context.compress.CompressionStrategy;
import com.agentx.ai.core.context.compress.LlmSummarizer;
import com.agentx.ai.core.context.compress.OffloadStore;
import com.agentx.ai.core.memory.store.SessionMessageStore;
import com.agentx.ai.core.trace.TraceManager;
import com.agentx.ai.core.trace.TraceStore;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ChatModel;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 压缩可观测性（T2.1 / T2.2）单元测试。
 *
 * <p>覆盖三条线上最常问、但上游完全答不了的问题：</p>
 * <ol>
 *   <li><b>为什么上下文没被压缩？</b> —— 断言 {@link CompactionResult} 的门禁原因与
 *       每个策略的判定明细（跳过 / 触发 / 失败）被完整产出；</li>
 *   <li><b>压缩是不是彻底失败了？</b> —— 断言全部策略抛异常时终态为
 *       {@link CompactionResult.Status#FAILED}，并产生 {@code log.error} 级别的信号；</li>
 *   <li><b>线上能不能查得到？</b> —— 断言「未压缩」也会写入 trace 表
 *       （{@code COMPACT} span，{@code success=0}），而不是只留一行 warn 日志。</li>
 * </ol>
 */
class CompactionObservabilityTest {

    // ==================== 门禁未过 ====================

    @Test
    @DisplayName("消息数不足时结果为 SKIPPED，门禁原因明确")
    void compact_fewMessages_resultSkippedWithGateReason() {
        AtomicReference<CompactionResult> ref = new AtomicReference<>();
        ContextCompactor compactor = compactor(policy(10, 100_000),
                List.of(new StubStrategy("S1", true, false)));

        compact(compactor, messages(2), 0, null, ref::set);

        CompactionResult result = ref.get();
        assertNotNull(result);
        assertEquals(CompactionResult.Status.SKIPPED, result.status());
        assertNotNull(result.gateReason());
        assertTrue(result.gateReason().contains("消息数不足"));
        assertFalse(result.compressed());
    }

    @Test
    @DisplayName("外层门禁未通过时结果为 SKIPPED，策略链不执行且无判定明细")
    void compact_outerGateNotPassed_resultSkippedWithoutDecisions() {
        AtomicReference<CompactionResult> ref = new AtomicReference<>();
        StubStrategy strategy = new StubStrategy("S1", true, false);
        ContextCompactor compactor = compactor(policy(100, 100_000), List.of(strategy));

        compact(compactor, messages(5), 0, null, ref::set);

        CompactionResult result = ref.get();
        assertEquals(CompactionResult.Status.SKIPPED, result.status());
        assertTrue(result.gateReason().contains("门禁未通过"));
        assertEquals(0, strategy.calls());
        assertTrue(result.decisions().isEmpty());
    }

    @Test
    @DisplayName("策略链为空时结果为 SKIPPED，原因标记为 NO_STRATEGY")
    void compact_emptyChain_resultSkipped() {
        AtomicReference<CompactionResult> ref = new AtomicReference<>();
        ContextCompactor compactor = compactor(policy(10, 100_000), List.of());

        compact(compactor, messages(20), 0, null, ref::set);

        CompactionResult result = ref.get();
        assertEquals(CompactionResult.Status.SKIPPED, result.status());
        assertTrue(result.gateReason().contains("策略链为空"));
    }

    // ==================== 触发压缩 ====================

    @Test
    @DisplayName("策略触发压缩时结果为 TRIGGERED，并记录触发者与前后 token/消息数")
    void compact_strategyTriggered_resultTriggered() {
        AtomicReference<CompactionResult> ref = new AtomicReference<>();
        StubStrategy strategy = new StubStrategy("L1-HistoricalToolList", true, false);
        ContextCompactor compactor = compactor(policy(10, 100_000), List.of(strategy));

        List<Message> messages = messages(20);
        compact(compactor, messages, 0, null, ref::set);

        CompactionResult result = ref.get();
        assertEquals(CompactionResult.Status.TRIGGERED, result.status());
        assertTrue(result.compressed());
        assertEquals("L1-HistoricalToolList", result.triggeredBy());
        assertNull(result.gateReason());
        assertEquals(1, result.decisions().size());
        assertEquals(CompactionDecision.Outcome.TRIGGERED, result.decisions().get(0).outcome());
        assertEquals(20, result.beforeMessages());
        assertEquals(20, result.afterMessages());
        assertTrue(result.beforeTokens() > 0);
    }

    @Test
    @DisplayName("链在第一个触发者处终止，后续策略不执行且不进入判定明细")
    void compact_triggerStopsChain_decisionsOnlyContainExecutedStrategies() {
        AtomicReference<CompactionResult> ref = new AtomicReference<>();
        StubStrategy first = new StubStrategy("S1", true, false);
        StubStrategy second = new StubStrategy("S2", true, false);
        ContextCompactor compactor = compactor(policy(10, 100_000), List.of(first, second));

        compact(compactor, messages(20), 0, null, ref::set);

        CompactionResult result = ref.get();
        assertEquals(1, result.decisions().size());
        assertEquals("S1", result.decisions().get(0).strategyName());
        assertEquals(0, second.calls());
    }

    // ==================== 全部跳过 ====================

    @Test
    @DisplayName("所有策略都判定跳过时结果为 SKIPPED，且每个策略都留下 SKIPPED 判定")
    void compact_allSkipped_resultSkippedWithFullDecisions() {
        AtomicReference<CompactionResult> ref = new AtomicReference<>();
        StubStrategy s1 = new StubStrategy("S1", false, false);
        StubStrategy s2 = new StubStrategy("S2", false, false);
        ContextCompactor compactor = compactor(policy(10, 100_000), List.of(s1, s2));

        compact(compactor, messages(20), 0, null, ref::set);

        CompactionResult result = ref.get();
        assertEquals(CompactionResult.Status.SKIPPED, result.status());
        assertFalse(result.allStrategiesFailed());
        assertEquals(2, result.skippedCount());
        assertEquals(0, result.failedCount());
        assertEquals(2, result.decisions().size());
        assertTrue(result.gateReason().contains("判定跳过"));
    }

    // ==================== 全部失败 ====================

    @Test
    @DisplayName("所有策略都抛异常时结果为 FAILED，并保留每个策略的失败原因")
    void compact_allFailed_resultFailedWithFailureDetails() {
        AtomicReference<CompactionResult> ref = new AtomicReference<>();
        StubStrategy s1 = new StubStrategy("S1", false, true);
        StubStrategy s2 = new StubStrategy("S2", false, true);
        ContextCompactor compactor = compactor(policy(10, 100_000), List.of(s1, s2));

        compact(compactor, messages(20), 0, null, ref::set);

        CompactionResult result = ref.get();
        assertEquals(CompactionResult.Status.FAILED, result.status());
        assertTrue(result.allStrategiesFailed());
        assertEquals(2, result.failedCount());
        assertTrue(result.gateReason().contains("均执行失败"));
        for (CompactionDecision decision : result.decisions()) {
            assertEquals(CompactionDecision.Outcome.FAILED, decision.outcome());
            assertNotNull(decision.detail(), "失败策略必须带失败原因，否则线上无法定位");
        }
    }

    @Test
    @DisplayName("部分策略失败、部分跳过时终态为 SKIPPED 而非 FAILED")
    void compact_partialFailure_resultSkippedNotFailed() {
        AtomicReference<CompactionResult> ref = new AtomicReference<>();
        StubStrategy failing = new StubStrategy("S1", false, true);
        StubStrategy skipping = new StubStrategy("S2", false, false);
        ContextCompactor compactor = compactor(policy(10, 100_000), List.of(failing, skipping));

        compact(compactor, messages(20), 0, null, ref::set);

        CompactionResult result = ref.get();
        assertEquals(CompactionResult.Status.SKIPPED, result.status());
        assertEquals(1, result.failedCount());
        assertEquals(1, result.skippedCount());
    }

    // ==================== trace 写入 ====================

    @Test
    @DisplayName("门禁未过时也会写 trace（success=0），让「为什么没压缩」可追溯")
    void compact_gateNotPassed_writesSkippedTrace() {
        RecordingTraceStore traceStore = new RecordingTraceStore();
        TraceManager traceManager = new TraceManager(traceStore, 1L, "conv-1", "u1", "master", null);
        ContextCompactor compactor = compactor(policy(100, 100_000),
                List.of(new StubStrategy("S1", true, false)));

        compact(compactor, messages(5), 3, traceManager, null);

        assertEquals(1, traceStore.skippedCount(), "门禁未过同样要落 trace");
        assertEquals("GATE", traceStore.lastSkippedStrategy());
        assertNotNull(traceStore.lastSkippedReason());
    }

    @Test
    @DisplayName("全部策略失败时写 trace，标识为 ALL_FAILED 且带失败明细")
    void compact_allFailed_writesSkippedTraceWithDetails() {
        RecordingTraceStore traceStore = new RecordingTraceStore();
        TraceManager traceManager = new TraceManager(traceStore, 1L, "conv-1", "u1", "master", null);
        ContextCompactor compactor = compactor(policy(10, 100_000),
                List.of(new StubStrategy("S1", false, true)));

        compact(compactor, messages(20), 4, traceManager, null);

        assertEquals(1, traceStore.skippedCount());
        assertEquals("ALL_FAILED", traceStore.lastSkippedStrategy());
        assertTrue(traceStore.lastSkippedDetail().contains("S1"));
    }

    @Test
    @DisplayName("压缩触发时不写 skipped trace（成功路径由 compaction trace 承载）")
    void compact_triggered_doesNotWriteSkippedTrace() {
        RecordingTraceStore traceStore = new RecordingTraceStore();
        TraceManager traceManager = new TraceManager(traceStore, 1L, "conv-1", "u1", "master", null);
        ContextCompactor compactor = compactor(policy(10, 100_000),
                List.of(new StubStrategy("S1", true, false)));

        compact(compactor, messages(20), 5, traceManager, null);

        assertEquals(0, traceStore.skippedCount());
        assertEquals(1, traceStore.compactionCount());
    }

    @Test
    @DisplayName("traceManager 为 null 时不抛异常")
    void compact_nullTraceManager_isSafe() {
        ContextCompactor compactor = compactor(policy(10, 100_000),
                List.of(new StubStrategy("S1", false, true)));

        compact(compactor, messages(20), 0, null, null); // 不抛异常即通过
    }

    // ==================== CompactionResult 序列化 ====================

    @Test
    @DisplayName("CompactionResult.toJson 包含状态、门禁原因与各策略判定")
    void compactionResult_toJson_containsKeyFields() {
        CompactionResult result = new CompactionResult(CompactionResult.Status.FAILED,
                "所有压缩策略均执行失败",
                List.of(CompactionDecision.failed("S1", "boom")),
                null, 100, 100, 10, 10, 7);

        String json = result.toJson();
        assertTrue(json.contains("\"status\":\"FAILED\""));
        assertTrue(json.contains("gateReason"));
        assertTrue(json.contains("\"strategy\":\"S1\""));
        assertTrue(json.contains("\"outcome\":\"FAILED\""));
        assertTrue(json.contains("boom"));
    }

    @Test
    @DisplayName("CompactionResult.toJson 转义引号与换行，避免破坏 JSON 结构")
    void compactionResult_toJson_escapesSpecialChars() {
        CompactionResult result = new CompactionResult(CompactionResult.Status.SKIPPED,
                "含\"引号\"\n换行",
                List.of(CompactionDecision.skipped("S1")), null, 1, 1, 1, 1, 1);

        String json = result.toJson();
        assertTrue(json.contains("\\\"引号\\\""));
        assertFalse(json.contains("\n"));
    }

    // ==================== 辅助 ====================

    /**
     * 调用压缩器并把结果投递给回调。
     *
     * <p>测试里不需要 conversationId / sessionId / userId（不触发持久化分支），
     * 因此固定传 null，只保留 round、traceManager 与结果回调三个有效入参。</p>
     */
    private void compact(ContextCompactor compactor, List<Message> messages, int round,
                         TraceManager traceManager,
                         java.util.function.Consumer<CompactionResult> sink) {
        compactor.compact(messages, "query", null, 0L, null, round, traceManager, sink);
    }

    private ContextCompactor compactor(ContextPolicy policy, List<CompressionStrategy> strategies) {
        return new ContextCompactor(policy, (ChatModel) null, (OffloadStore) null,
                (SessionMessageStore) null, strategies, (LlmSummarizer) null, "master", null);
    }

    private ContextPolicy policy(int msgThreshold, int tokenThreshold) {
        return ContextPolicy.builder()
                .msgThreshold(msgThreshold)
                .tokenThreshold(tokenThreshold)
                .build();
    }

    private List<Message> messages(int count) {
        List<Message> list = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            list.add(i % 2 == 0 ? new UserMessage("u" + i) : new AssistantMessage("a" + i));
        }
        return list;
    }

    /**
     * 桩策略：可配置返回 true / false / 抛异常，并记录调用次数。
     */
    private static class StubStrategy implements CompressionStrategy {
        private final String strategyName;
        private final boolean result;
        private final boolean throwOnCall;
        private final AtomicInteger calls = new AtomicInteger();

        StubStrategy(String strategyName, boolean result, boolean throwOnCall) {
            this.strategyName = strategyName;
            this.result = result;
            this.throwOnCall = throwOnCall;
        }

        @Override
        public boolean tryCompress(CompressionContext ctx) {
            calls.incrementAndGet();
            if (throwOnCall) {
                throw new IllegalStateException("策略 " + strategyName + " 模拟异常");
            }
            return result;
        }

        @Override
        public String name() {
            return strategyName;
        }

        int calls() {
            return calls.get();
        }
    }

    /**
     * 记录型 {@link TraceStore} —— 覆写写库方法，把「压缩未发生」的 trace 拦下来做断言。
     */
    private static class RecordingTraceStore extends TraceStore {

        private final AtomicInteger skipped = new AtomicInteger();
        private final AtomicInteger compaction = new AtomicInteger();
        private volatile String lastSkippedStrategy;
        private volatile String lastSkippedReason;
        private volatile String lastSkippedDetail;

        RecordingTraceStore() {
            super(null);
        }

        @Override
        public void saveCompactionSkipped(long sessionId, String conversationId, String userId,
                                          String agentKey, String parentToolCallId, int round,
                                          String strategy, String reason, String detailJson,
                                          long durationMs, LocalDateTime eventTime) {
            skipped.incrementAndGet();
            lastSkippedStrategy = strategy;
            lastSkippedReason = reason;
            lastSkippedDetail = detailJson;
        }

        @Override
        public long saveCompaction(long sessionId, String conversationId, String userId, String agentKey,
                                   String parentToolCallId, int round,
                                   String strategy, String summaryJson,
                                   long durationMs, LocalDateTime eventTime) {
            compaction.incrementAndGet();
            return 1L;
        }

        int skippedCount() {
            return skipped.get();
        }

        int compactionCount() {
            return compaction.get();
        }

        String lastSkippedStrategy() {
            return lastSkippedStrategy;
        }

        String lastSkippedReason() {
            return lastSkippedReason;
        }

        String lastSkippedDetail() {
            return lastSkippedDetail;
        }
    }
}
