package com.agentx.ai.core.agent.internal;

import java.util.Set;

/**
 * 工具执行重试策略。
 *
 * <p><b>要解决的问题</b>：工具执行失败（网络抖动、临时 IO 阻塞、MCP 服务短暂不可用）
 * 时，当前实现是一次性失败 —— 工具错误 JSON 直接进入消息链，LLM 只能看到失败，
 * 而没有「再试一次」的机会。这对只读工具（读文件、grep、列目录）是纯粹的损失：
 * 一次瞬时抖动就导致整轮推理作废。</p>
 *
 * <p><b>但绝不能无条件重试</b>：写文件、执行 shell、提交订单这类工具重试会产生
 * <b>重复副作用</b> —— 文件被写两次、命令被执行两次。所以本策略只对
 * <b>显式声明为幂等</b>的工具重试。</p>
 *
 * <p><b>默认关闭</b>（{@link #DISABLED}）：框架无从得知某个业务工具是否幂等，
 * 贸然默认开启可能造成重复副作用。需要时由使用者显式配置。</p>
 *
 * <p><b>退避</b>：指数退避 {@code initialBackoff * multiplier^(attempt-1)}，
 * 上限 {@code maxBackoff}。第 1 次重试等待 {@code initialBackoff}。</p>
 *
 * @author agentx-practice
 */
public class ToolRetryPolicy {

    /**
     * 默认识别的幂等工具名（只读工具 —— 重复执行不产生副作用）。
     *
     * <p>这份名单是<b>保守的默认集合</b>：只包含框架自带的、语义确定为只读的工具。
     * 用户自定义工具需要显式加入 {@code idempotentTools}。</p>
     */
    private static final Set<String> DEFAULT_IDEMPOTENT_TOOLS = Set.of(
            "read_file", "list_files", "glob_files", "grep", "context_reload");

    /** 不重试（默认）。 */
    public static final ToolRetryPolicy DISABLED = builder().build();

    private final Set<String> idempotentTools;
    private final int maxRetries;
    private final long initialBackoffMillis;
    private final double backoffMultiplier;
    private final long maxBackoffMillis;

    private ToolRetryPolicy(Builder builder) {
        this.idempotentTools = Set.copyOf(builder.idempotentTools);
        this.maxRetries = builder.maxRetries;
        this.initialBackoffMillis = builder.initialBackoffMillis;
        this.backoffMultiplier = builder.backoffMultiplier;
        this.maxBackoffMillis = builder.maxBackoffMillis;
    }

    public static Builder builder() {
        return new Builder();
    }

    /**
     * 是否启用重试。
     */
    public boolean enabled() {
        return maxRetries > 0;
    }

    /**
     * 该工具是否允许重试。
     *
     * <p>判定依据只有一条：<b>工具是否在幂等名单里</b>。
     * 名单外的工具一律不重试 —— 宁可少一次机会，也不承担重复副作用的风险。</p>
     */
    public boolean isRetryable(String toolName) {
        return enabled() && toolName != null && idempotentTools.contains(toolName);
    }

    /**
     * 最大重试次数（不含首次执行）。
     */
    public int maxRetries() {
        return maxRetries;
    }

    /**
     * 第 {@code attempt} 次重试前的等待时长（毫秒）。
     *
     * @param attempt 从 1 开始的重试序号
     */
    public long backoffMillis(int attempt) {
        if (attempt <= 0) {
            return 0L;
        }
        double delay = initialBackoffMillis * Math.pow(backoffMultiplier, attempt - 1);
        return (long) Math.min(delay, (double) maxBackoffMillis);
    }

    /**
     * 已声明为幂等的工具名（只读快照）。
     */
    public Set<String> idempotentTools() {
        return idempotentTools;
    }

    public static class Builder {
        private final Set<String> idempotentTools = new java.util.LinkedHashSet<>(DEFAULT_IDEMPOTENT_TOOLS);
        private int maxRetries = 0;
        private long initialBackoffMillis = 200L;
        private double backoffMultiplier = 2.0d;
        private long maxBackoffMillis = 5_000L;

        /**
         * 最大重试次数（不含首次执行）。0 表示不重试。
         */
        public Builder maxRetries(int v) {
            this.maxRetries = Math.max(0, v);
            return this;
        }

        /**
         * 追加幂等工具名。
         */
        public Builder idempotentTool(String toolName) {
            if (toolName != null && !toolName.isBlank()) {
                this.idempotentTools.add(toolName.trim());
            }
            return this;
        }

        /**
         * 追加多个幂等工具名。
         */
        public Builder idempotentTools(Iterable<String> toolNames) {
            if (toolNames != null) {
                for (String name : toolNames) {
                    idempotentTool(name);
                }
            }
            return this;
        }

        /**
         * 覆盖幂等工具名单（不再包含默认的只读工具）。
         */
        public Builder replaceIdempotentTools(Iterable<String> toolNames) {
            this.idempotentTools.clear();
            return idempotentTools(toolNames);
        }

        /**
         * 首次重试前的等待时长（毫秒）。
         */
        public Builder initialBackoffMillis(long v) {
            this.initialBackoffMillis = Math.max(0L, v);
            return this;
        }

        /**
         * 退避倍数。
         */
        public Builder backoffMultiplier(double v) {
            this.backoffMultiplier = Math.max(1.0d, v);
            return this;
        }

        /**
         * 单次等待上限（毫秒）。
         */
        public Builder maxBackoffMillis(long v) {
            this.maxBackoffMillis = Math.max(0L, v);
            return this;
        }

        public ToolRetryPolicy build() {
            return new ToolRetryPolicy(this);
        }
    }
}
