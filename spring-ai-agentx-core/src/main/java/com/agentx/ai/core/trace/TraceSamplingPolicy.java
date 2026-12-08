package com.agentx.ai.core.trace;

import java.util.Set;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Trace 采样策略。
 *
 * <p><b>要解决的问题</b>：trace 表是<b>全量写入</b>的 —— 每一轮 LLM 调用、
 * 每一次工具执行都落一条 span。在高并发场景下，这会带来两个现实问题：</p>
 * <ol>
 *   <li><b>存储成本</b> —— 工具结果可能动辄几万字符，全量写入的表体积增长极快；</li>
 *   <li><b>写入放大</b> —— 每条 span 都是一次同步 JDBC 写，会成为 Agent 主链路的
 *       吞吐瓶颈（写库耗时直接算进用户的端到端延迟）。</li>
 * </ol>
 *
 * <p><b>但不能简单地「按比例丢弃」</b>：失败的 span 恰恰是最该保留的 ——
 * 它们是排查线上问题的唯一线索。所以本策略的设计是：</p>
 * <ul>
 *   <li><b>成功 span 按比例采样</b> —— 常规流量只保留一部分；</li>
 *   <li><b>失败 span 永不丢弃</b> —— 错误永远记录；</li>
 *   <li><b>可按会话强制全量</b> —— 指定的会话 ID（灰度、复现问题）始终全量记录。</li>
 * </ul>
 *
 * <p><b>默认全量采样</b>（rate = 1.0）：采样是有损的，不能默认开启 ——
 * 否则使用者会突然发现「昨天还能查到的 trace 现在查不到了」。
 * 是否采样、采样多少，应由使用者在知情后决定。</p>
 *
 * @author agentx-practice
 */
public class TraceSamplingPolicy {

    /** 全量采样（默认）。 */
    public static final TraceSamplingPolicy ALL = builder().build();

    private final double rate;
    private final boolean sampleFailures;
    private final java.util.Set<String> alwaysSampleConversations;
    private final AtomicLong sampledCount = new AtomicLong(0);
    private final AtomicLong skippedCount = new AtomicLong(0);

    private TraceSamplingPolicy(Builder builder) {
        this.rate = builder.rate;
        this.sampleFailures = builder.sampleFailures;
        this.alwaysSampleConversations = Set.copyOf(builder.alwaysSampleConversations);
    }

    public static Builder builder() {
        return new Builder();
    }

    /**
     * 是否全量采样（不做任何丢弃）。
     */
    public boolean sampleAll() {
        return rate >= 1.0d && alwaysSampleConversations.isEmpty();
    }

    /**
     * 该 span 是否应该被记录。
     *
     * @param success        span 是否成功（失败 span 的处理受 {@code sampleFailures} 控制）
     * @param conversationId 会话 ID（命中强制全量名单时始终记录）
     */
    public boolean shouldSample(boolean success, String conversationId) {
        if (sampleAll()) {
            return true;
        }
        if (conversationId != null && alwaysSampleConversations.contains(conversationId)) {
            return true;
        }
        if (!success && sampleFailures) {
            // 失败 span 永不丢弃 —— 它们是排查线上问题的唯一线索
            return true;
        }
        if (rate <= 0.0d) {
            return false;
        }
        if (rate >= 1.0d) {
            return true;
        }
        return ThreadLocalRandom.current().nextDouble() < rate;
    }

    /**
     * 采样率（0.0 - 1.0）。
     */
    public double rate() {
        return rate;
    }

    /**
     * 失败 span 是否始终记录。
     */
    public boolean sampleFailures() {
        return sampleFailures;
    }

    public static class Builder {
        private double rate = 1.0d;
        private boolean sampleFailures = true;
        private final java.util.Set<String> alwaysSampleConversations = new java.util.LinkedHashSet<>();

        /**
         * 采样率（0.0 - 1.0）。1.0 表示全量，0.0 表示只保留失败 span。
         */
        public Builder rate(double v) {
            this.rate = Math.max(0.0d, Math.min(1.0d, v));
            return this;
        }

        /**
         * 失败 span 是否始终记录。默认 true。
         */
        public Builder sampleFailures(boolean v) {
            this.sampleFailures = v;
            return this;
        }

        /**
         * 指定会话始终全量记录（灰度、问题复现）。
         */
        public Builder alwaysSampleConversation(String conversationId) {
            if (conversationId != null && !conversationId.isBlank()) {
                this.alwaysSampleConversations.add(conversationId.trim());
            }
            return this;
        }

        public TraceSamplingPolicy build() {
            return new TraceSamplingPolicy(this);
        }
    }
}
