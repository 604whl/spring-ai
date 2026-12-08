package com.agentx.ai.core.trace;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.LocalDateTime;

/**
 * 每对话一个实例，持有 sessionId + conversationId + TraceStore。
 * 由 AgentLoopExecutor 在每次 call/stream 时创建并存入 AgentRuntimeContext。
 *
 * <p>created_at 统一在管理器侧捕获事件发生时刻，与实际入库时刻解耦。
 *
 * <p><b>脱敏与采样</b>：所有 span 的写入都经过本类，因此脱敏与采样只需在此处
 * 实现一次 —— 覆盖 LLM / TOOL / COMPACT 三类 span，且未来新增 span 类型不会漏掉。</p>
 *
 * @author bigchui
 */
public class TraceManager {

    private static final Logger log = LoggerFactory.getLogger(TraceManager.class);

    private final TraceStore traceStore;
    private final long sessionId;
    private final String conversationId;
    private final String userId;
    private final String agentKey;
    private final String parentToolCallId;
    /** 脱敏器（对工具入参/结果、LLM 输入输出生效）。 */
    private final TraceSanitizer sanitizer;
    /** 采样策略（决定 span 是否落库）。 */
    private final TraceSamplingPolicy samplingPolicy;
    /** 本次调用被采样丢弃的 span 数（由本 TraceManager 实例独占计数）。 */
    private final java.util.concurrent.atomic.AtomicLong skippedSpanCount =
            new java.util.concurrent.atomic.AtomicLong(0);

    public TraceManager(TraceStore traceStore, long sessionId, String conversationId, String userId,
                        String agentKey, String parentToolCallId) {
        this(traceStore, sessionId, conversationId, userId, agentKey, parentToolCallId,
                TraceSanitizer.DISABLED, TraceSamplingPolicy.ALL);
    }

    public TraceManager(TraceStore traceStore, long sessionId, String conversationId, String userId,
                        String agentKey, String parentToolCallId,
                        TraceSanitizer sanitizer, TraceSamplingPolicy samplingPolicy) {
        this.traceStore = traceStore;
        this.sessionId = sessionId;
        this.conversationId = conversationId;
        this.userId = userId;
        this.agentKey = agentKey;
        this.parentToolCallId = parentToolCallId;
        this.sanitizer = sanitizer != null ? sanitizer : TraceSanitizer.DISABLED;
        this.samplingPolicy = samplingPolicy != null ? samplingPolicy : TraceSamplingPolicy.ALL;
    }

    /**
     * 当前生效的脱敏器。
     */
    public TraceSanitizer sanitizer() {
        return sanitizer;
    }

    /**
     * 当前生效的采样策略。
     */
    public TraceSamplingPolicy samplingPolicy() {
        return samplingPolicy;
    }

    /**
     * 脱敏一段文本。脱敏器未启用时原样返回。
     */
    private String sanitize(String value) {
        if (value == null) {
            return null;
        }
        try {
            return sanitizer.sanitize(value);
        } catch (Exception e) {
            // 脱敏失败不能影响主流程 —— 但也不能把原文写回去（那等于没脱敏）
            log.warn("[TraceManager] Sanitize failed, writing masked placeholder: {}", e.getMessage());
            return "[sanitize-failed]";
        }
    }

    /**
     * 采样判定。命中则写入，否则跳过（失败 span 的处理由采样策略决定）。
     */
    private boolean sample(boolean success) {
        try {
            boolean sampled = samplingPolicy.shouldSample(success, conversationId);
            if (!sampled) {
                skippedSpanCount.incrementAndGet();
            }
            return sampled;
        } catch (Exception e) {
            // 采样异常不能丢 trace —— 保守地记录
            log.warn("[TraceManager] Sampling check failed, recording span: {}", e.getMessage());
            return true;
        }
    }

    /**
     * 本次调用因采样被丢弃的 span 数。
     */
    public long skippedSpanCount() {
        return skippedSpanCount.get();
    }

    public long getSessionId() {
        return sessionId;
    }

    /**
     * 由「记录时刻 − 耗时」反推 span 开始时刻，与 OTel span 的 start_time 语义对齐。
     */
    private static LocalDateTime spanStartTime(long durationMs) {
        return LocalDateTime.now().minusNanos(durationMs * 1_000_000);
    }

    /**
     * 记录一次 LLM 调用 trace。
     */
    public void trace(int round, String inputData, String outputData, String think,
                      int promptTokens, int completionTokens, long durationMs) {
        trace(round, inputData, outputData, think, promptTokens, completionTokens, durationMs, null);
    }

    /**
     * 记录一次 LLM 调用 trace，可指定所属 COMPACT span id（压缩摘要 LLM 挂在 COMPACT 下）。
     */
    public void trace(int round, String inputData, String outputData, String think,
                      int promptTokens, int completionTokens, long durationMs, Long compactId) {
        if (!sample(true)) {
            return;
        }
        traceStore.save(sessionId, conversationId, userId, agentKey, parentToolCallId, round,
                sanitize(inputData), sanitize(outputData), sanitize(think),
                promptTokens, completionTokens, durationMs, true, null,
                spanStartTime(durationMs), compactId);
    }

    /**
     * 记录一次失败的 LLM 调用 trace。
     */
    public void traceError(int round, String inputData, long durationMs, String errorMessage) {
        if (!sample(false)) {
            return;
        }
        traceStore.save(sessionId, conversationId, userId, agentKey, parentToolCallId, round,
                sanitize(inputData), null, null,
                0, 0, durationMs, false, sanitize(errorMessage),
                spanStartTime(durationMs), null);
    }

    /**
     * 记录一次工具执行 trace（TOOL Span）。
     *
     * @param round          发起该工具调用的 LLM 轮次
     * @param toolName       工具名
     * @param toolCallId     模型 tool_calls 的调用ID
     * @param arguments      工具入参 JSON
     * @param result         工具结果（失败时可为 null）
     * @param success        是否成功
     * @param durationMs     工具执行耗时（毫秒）
     * @param errorMessage   失败原因（成功时为 null）
     */
    public void traceTool(int round, String toolName, String toolCallId,
                          String arguments, String result,
                          boolean success, long durationMs, String errorMessage) {
        if (!sample(success)) {
            return;
        }
        traceStore.saveTool(sessionId, conversationId, userId, agentKey, parentToolCallId, round,
                toolName, toolCallId, sanitize(arguments), sanitize(result),
                success, durationMs, sanitize(errorMessage),
                spanStartTime(durationMs));
    }

    /**
     * 记录一次上下文压缩 trace（COMPACT Span）。
     *
     * @param round       触发压缩的 LLM 轮次
     * @param strategy    压缩策略名（L1-L6）
     * @param summaryJson 压缩详情 JSON（前后 token/消息数等）
     * @param durationMs  压缩耗时（毫秒）
     */
    public long traceCompaction(int round, String strategy, String summaryJson, long durationMs) {
        if (!sample(true)) {
            return 0L;
        }
        return traceStore.saveCompaction(sessionId, conversationId, userId, agentKey, parentToolCallId, round,
                strategy, sanitize(summaryJson), durationMs,
                spanStartTime(durationMs));
    }

    /**
     * 记录一次上下文压缩<b>未发生</b>的 trace（COMPACT span，success=0）。
     *
     * <p>用于「压缩没发生」的场景可观测性：</p>
     * <ul>
     *   <li>外层门禁未通过 —— 上下文还没到需要压缩的规模；</li>
     *   <li>所有策略都判定跳过 —— 有策略不适用；</li>
     *   <li>所有策略都失败 —— <b>异常终态</b>，上下文会静默膨胀直到撑爆 token 预算。</li>
     * </ul>
     *
     * <p>原实现中这三种情况只有一行日志，线上完全不可见 ——
     * 「为什么上下文没被压缩」是最常见的排查问题。</p>
     *
     * @param round      当前 LLM 轮次
     * @param strategy   压缩标识（GATE / NO_STRATEGY / ALL_SKIPPED / ALL_FAILED）
     * @param reason     未压缩原因
     * @param detailJson 判定明细 JSON（各策略的跳过/失败原因）
     * @param durationMs 耗时（毫秒）
     */
    public void traceCompactionSkipped(int round, String strategy, String reason, String detailJson,
                                       long durationMs) {
        // 压缩未发生（含全部失败）属于异常信号，按失败处理 —— 永不因采样而丢弃
        if (!sample(false)) {
            return;
        }
        traceStore.saveCompactionSkipped(sessionId, conversationId, userId, agentKey, parentToolCallId, round,
                strategy, sanitize(reason), sanitize(detailJson), durationMs,
                spanStartTime(durationMs));
    }
}
