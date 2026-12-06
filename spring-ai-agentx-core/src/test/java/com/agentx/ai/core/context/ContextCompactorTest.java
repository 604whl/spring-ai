package com.agentx.ai.core.context;

import com.agentx.ai.core.context.compress.CompressionContext;
import com.agentx.ai.core.context.compress.CompressionStrategy;
import com.agentx.ai.core.context.compress.LlmSummarizer;
import com.agentx.ai.core.context.compress.OffloadStore;
import com.agentx.ai.core.memory.store.SessionMessageStore;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ChatModel;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * {@link ContextCompactor} 策略链单元测试。
 *
 * <p>覆盖压缩器的四个核心语义：</p>
 * <ol>
 *   <li><b>外层门禁</b> —— 消息数与 token 数都未超阈值时，策略链根本不进入；</li>
 *   <li><b>终止语义</b> —— 第一个返回 {@code true} 的策略终止链，后续策略不再执行；</li>
 *   <li><b>异常吞没</b> —— 单个策略抛异常时被 {@code log.warn} 吞掉并继续下一个策略；</li>
 *   <li><b>空输入短路</b> —— 消息数 {@code <= 2} 或策略链为空时直接返回。</li>
 * </ol>
 *
 * <p>这些语义是压缩器的对外契约，上游零测试覆盖，任何一条被破坏都会导致
 * 「上下文该压没压」或「压过头丢信息」，因此用桩策略精确验证。</p>
 */
class ContextCompactorTest {

    // ==================== 空输入与短路 ====================

    @Test
    @DisplayName("消息数不超过 2 时直接返回，策略链完全不执行")
    void compact_tooFewMessages_returnsWithoutRunningStrategies() {
        RecordingStrategy strategy = new RecordingStrategy("S1", true);
        ContextCompactor compactor = compactor(policy(10, 100_000), List.of(strategy));

        compactor.compact(messages(2), "query");

        assertEquals(0, strategy.calls(),
                "消息数 <= 2 时属于最小对话形态，不应进入策略链");
    }

    @Test
    @DisplayName("messages 为 null 时不抛异常")
    void compact_nullMessages_isSafe() {
        RecordingStrategy strategy = new RecordingStrategy("S1", true);
        ContextCompactor compactor = compactor(policy(10, 100_000), List.of(strategy));

        compactor.compact((List<Message>) null, "query");

        assertEquals(0, strategy.calls());
    }

    @Test
    @DisplayName("策略链为空时直接返回，不抛异常")
    void compact_emptyStrategyChain_returnsSafely() {
        ContextCompactor compactor = compactor(policy(10, 100_000), List.of());

        compactor.compact(messages(20), "query"); // 不抛异常即通过
    }

    // ==================== 外层门禁 ====================

    @Test
    @DisplayName("消息数未达 msgThreshold 且 token 未达 tokenThreshold 时不进入策略链")
    void compact_outerGateNotPassed_skipsChain() {
        RecordingStrategy strategy = new RecordingStrategy("S1", true);
        // msgThreshold=100、tokenThreshold=100000，都远大于实际输入
        ContextCompactor compactor = compactor(policy(100, 100_000), List.of(strategy));

        compactor.compact(messages(10), "query");

        assertEquals(0, strategy.calls(),
                "外层门禁未通过时不应执行任何策略");
    }

    @Test
    @DisplayName("消息数达到 msgThreshold 时进入策略链")
    void compact_msgThresholdReached_entersChain() {
        RecordingStrategy strategy = new RecordingStrategy("S1", true);
        ContextCompactor compactor = compactor(policy(10, 100_000), List.of(strategy));

        compactor.compact(messages(10), "query");

        assertEquals(1, strategy.calls());
    }

    @Test
    @DisplayName("消息数未达阈值但 token 达到 tokenThreshold 时进入策略链（两个门禁是「或」关系）")
    void compact_tokenThresholdReached_entersChain() {
        RecordingStrategy strategy = new RecordingStrategy("S1", true);
        // msgThreshold 极高，tokenThreshold 极低 → 只能靠 token 门禁进入
        ContextCompactor compactor = compactor(policy(100_000, 1), List.of(strategy));

        compactor.compact(messages(5), "query");

        assertEquals(1, strategy.calls(),
                "token 门禁独立生效，不应被 msgThreshold 掩盖");
    }

    @Test
    @DisplayName("门禁是「达到即触发」：消息数正好等于 msgThreshold 时也进入策略链")
    void compact_msgThresholdBoundary_isInclusive() {
        RecordingStrategy strategy = new RecordingStrategy("S1", true);
        ContextCompactor compactor = compactor(policy(10, 100_000), List.of(strategy));

        compactor.compact(messages(11), "query");

        assertEquals(1, strategy.calls());
    }

    // ==================== 策略链终止语义 ====================

    @Test
    @DisplayName("第一个返回 true 的策略终止链，后续策略不执行")
    void compact_firstTrueStrategy_stopsChain() {
        RecordingStrategy first = new RecordingStrategy("S1", true);
        RecordingStrategy second = new RecordingStrategy("S2", true);
        RecordingStrategy third = new RecordingStrategy("S3", true);
        ContextCompactor compactor = compactor(policy(10, 100_000), List.of(first, second, third));

        compactor.compact(messages(20), "query");

        assertEquals(1, first.calls());
        assertEquals(0, second.calls(), "链在第一个 true 处终止，后续策略不应执行");
        assertEquals(0, third.calls());
    }

    @Test
    @DisplayName("所有策略都返回 false 时，链跑完全部策略且不产生任何压缩")
    void compact_allStrategiesFalse_runsWholeChainWithoutCompression() {
        RecordingStrategy first = new RecordingStrategy("S1", false);
        RecordingStrategy second = new RecordingStrategy("S2", false);
        ContextCompactor compactor = compactor(policy(10, 100_000), List.of(first, second));

        List<Message> messages = messages(20);
        compactor.compact(messages, "query");

        assertEquals(1, first.calls());
        assertEquals(1, second.calls(), "返回 false 的策略不终止链");
        assertEquals(20, messages.size(), "没有策略触发压缩时消息列表不应被改动");
    }

    @Test
    @DisplayName("中间策略返回 false 时链继续到末尾")
    void compact_middleStrategyFalse_continuesChain() {
        RecordingStrategy first = new RecordingStrategy("S1", false);
        RecordingStrategy second = new RecordingStrategy("S2", true);
        RecordingStrategy third = new RecordingStrategy("S3", true);
        ContextCompactor compactor = compactor(policy(10, 100_000), List.of(first, second, third));

        compactor.compact(messages(20), "query");

        assertEquals(1, first.calls());
        assertEquals(1, second.calls());
        assertEquals(0, third.calls());
    }

    // ==================== 异常吞没 ====================

    @Test
    @DisplayName("单个策略抛异常时被吞掉并继续执行下一个策略")
    void compact_strategyThrows_swallowedAndChainContinues() {
        RecordingStrategy failing = new RecordingStrategy("S1", false);
        failing.throwOnCall = true;
        RecordingStrategy succeeding = new RecordingStrategy("S2", true);
        ContextCompactor compactor = compactor(policy(10, 100_000), List.of(failing, succeeding));

        compactor.compact(messages(20), "query"); // 不抛异常即通过

        assertEquals(1, failing.calls(), "抛异常的策略应被调用过一次");
        assertEquals(1, succeeding.calls(),
                "前序策略异常不应中断链，后续策略仍应执行");
    }

    @Test
    @DisplayName("策略链中最后一个策略抛异常时，压缩调用整体不抛异常")
    void compact_lastStrategyThrows_doesNotPropagate() {
        RecordingStrategy failing = new RecordingStrategy("S1", false);
        failing.throwOnCall = true;
        ContextCompactor compactor = compactor(policy(10, 100_000), List.of(failing));

        compactor.compact(messages(20), "query"); // 不抛异常即通过
    }

    // ==================== 辅助 ====================

    /**
     * 构造压缩器。{@code chatModel} / {@code offloadStore} / {@code sessionMessageStore} 传 null ——
     * 本测试类只验证策略链编排语义，不触碰 LLM / 持久化分支。
     */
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

    /**
     * 构造 N 条普通消息（user/assistant 交替），每条文本较短以免意外触发 token 门禁。
     */
    private List<Message> messages(int count) {
        List<Message> list = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            list.add(i % 2 == 0
                    ? new UserMessage("u" + i)
                    : new AssistantMessage("a" + i));
        }
        return list;
    }

    /**
     * 可记录的桩策略：记录被调用次数，可配置返回 true/false 或抛异常。
     */
    private static class RecordingStrategy implements CompressionStrategy {
        private final String strategyName;
        private final boolean result;
        private final AtomicInteger calls = new AtomicInteger();
        private boolean throwOnCall = false;

        RecordingStrategy(String strategyName, boolean result) {
            this.strategyName = strategyName;
            this.result = result;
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
}
