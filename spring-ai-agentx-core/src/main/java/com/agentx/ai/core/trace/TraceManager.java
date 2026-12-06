package com.agentx.ai.core.trace;

import java.time.LocalDateTime;

/**
 * 每对话一个实例，持有 sessionId + conversationId + TraceStore。
 * 由 AgentLoopExecutor 在每次 call/stream 时创建并存入 AgentRuntimeContext。
 *
 * <p>created_at 统一在管理器侧捕获事件发生时刻，与实际入库时刻解耦。
 *
 * @author bigchui
 */
public class TraceManager {

    private final TraceStore traceStore;
    private final long sessionId;
    private final String conversationId;
    private final String userId;
    private final String agentKey;
    private final String parentToolCallId;

    public TraceManager(TraceStore traceStore, long sessionId, String conversationId, String userId,
                        String agentKey, String parentToolCallId) {
        this.traceStore = traceStore;
        this.sessionId = sessionId;
        this.conversationId = conversationId;
        this.userId = userId;
        this.agentKey = agentKey;
        this.parentToolCallId = parentToolCallId;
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
        traceStore.save(sessionId, conversationId, userId, agentKey, parentToolCallId, round,
                inputData, outputData, think,
                promptTokens, completionTokens, durationMs, true, null,
                spanStartTime(durationMs), compactId);
    }

    /**
     * 记录一次失败的 LLM 调用 trace。
     */
    public void traceError(int round, String inputData, long durationMs, String errorMessage) {
        traceStore.save(sessionId, conversationId, userId, agentKey, parentToolCallId, round,
                inputData, null, null,
                0, 0, durationMs, false, errorMessage,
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
        traceStore.saveTool(sessionId, conversationId, userId, agentKey, parentToolCallId, round,
                toolName, toolCallId, arguments, result,
                success, durationMs, errorMessage,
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
        return traceStore.saveCompaction(sessionId, conversationId, userId, agentKey, parentToolCallId, round,
                strategy, summaryJson, durationMs,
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
        traceStore.saveCompactionSkipped(sessionId, conversationId, userId, agentKey, parentToolCallId, round,
                strategy, reason, detailJson, durationMs,
                spanStartTime(durationMs));
    }
}
