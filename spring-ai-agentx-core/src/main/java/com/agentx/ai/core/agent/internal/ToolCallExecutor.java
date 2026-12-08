package com.agentx.ai.core.agent.internal;

import com.agentx.ai.core.context.compress.OffloadStore;
import com.agentx.ai.core.hook.HookManager;
import com.agentx.ai.core.hook.AfterToolExecutionEvent;
import com.agentx.ai.core.hook.BeforeToolExecutionEvent;
import com.agentx.ai.core.model.AgentStreamEvent;
import com.agentx.ai.core.model.PauseState;
import com.agentx.ai.core.model.PendingToolCall;
import com.agentx.ai.core.model.RunnableParams;
import com.agentx.ai.core.prompt.PromptConstants;
import com.agentx.ai.core.stage.AgentRuntimeContext;
import com.alibaba.fastjson2.JSON;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.ToolCallback;
import reactor.core.publisher.Sinks;
import reactor.core.scheduler.Schedulers;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicIntegerArray;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 工具调用执行器 — 负责工具执行、结果收集、消息组装。
 *
 * <ul>
 *   <li>单个工具执行（含参数替换和错误处理）</li>
 *   <li>异步批量工具执行（保证顺序）</li>
 *   <li>暂停/恢复时的工具结果解析</li>
 *   <li>工具调用消息组装</li>
 * </ul>
 *
 * @author bigchui
 */
public class ToolCallExecutor {

    private static final Logger log = LoggerFactory.getLogger(ToolCallExecutor.class);

    private static final Set<String> APPROVAL_KEYWORDS = Set.of(
            "ok", "yes", "y", "好", "好的", "确认", "同意", "是", "是的", "approve", "confirm");

    /** 工具结果源头卸载时，首尾各保留的预览字符数。 */
    private static final int TOOL_RESULT_PREVIEW_CHARS = 1000;

    /** 不参与工具结果源头卸载的工具：自带分页或返回天然小，卸载反而造成「读 → 卸载 → 取回」循环。 */
    private static final Set<String> EVICTION_EXCLUDED_TOOLS = Set.of(
            "context_reload", "read_file", "write_file", "edit_file",
            "list_files", "glob_files", "grep", "TodoWrite");

    /**
     * 工具执行超时默认阈值（毫秒）。0 表示<b>禁用</b>超时保护（保持上游默认行为）。
     *
     * <p>默认关闭的理由：工具执行时长高度依赖业务（本地文件读秒级、远程 MCP 可能分钟级），
     * 框架无从得知合理上限，贸然设默认值会误伤慢但正常的工具。
     * 需要保护时由使用者显式配置 {@link #toolExecutionTimeoutMillis}。</p>
     */
    public static final long DEFAULT_TOOL_EXECUTION_TIMEOUT_MILLIS = 0L;

    private final Map<String, ToolCallback> toolMap;
    private final ObjectMapper objectMapper;
    private final String askUserToolName;
    private final HookManager hookManager;
    private final OffloadStore offloadStore;
    private final int toolResultEvictionChars;

    /**
     * 工具执行超时阈值（毫秒）。{@code <= 0} 表示禁用超时保护。
     *
     * <p>异步工具执行原本<b>没有任何超时机制</b>：工具卡死（网络挂起、线程死锁）会导致
     * {@code completedCount} 永远达不到 total → 消息链不闭合 → Agent 循环永久阻塞、
     * 会话状态永远不落库。启用超时后，看门狗线程会在阈值到达时替卡死的工具结算，
     * 保证「每个 tool_call 必跟 tool 响应」的协议不变量始终成立。</p>
     */
    private final long toolExecutionTimeoutMillis;

    /**
     * 工具失败重试策略（仅对显式声明幂等的工具生效）。
     */
    private final ToolRetryPolicy retryPolicy;

    public ToolCallExecutor(Map<String, ToolCallback> toolMap, ObjectMapper objectMapper,
                            String askUserToolName, HookManager hookManager,
                            OffloadStore offloadStore, int toolResultEvictionChars) {
        this(toolMap, objectMapper, askUserToolName, hookManager, offloadStore,
                toolResultEvictionChars, DEFAULT_TOOL_EXECUTION_TIMEOUT_MILLIS);
    }

    public ToolCallExecutor(Map<String, ToolCallback> toolMap, ObjectMapper objectMapper,
                            String askUserToolName, HookManager hookManager,
                            OffloadStore offloadStore, int toolResultEvictionChars,
                            long toolExecutionTimeoutMillis) {
        this(toolMap, objectMapper, askUserToolName, hookManager, offloadStore,
                toolResultEvictionChars, toolExecutionTimeoutMillis, ToolRetryPolicy.DISABLED);
    }

    public ToolCallExecutor(Map<String, ToolCallback> toolMap, ObjectMapper objectMapper,
                            String askUserToolName, HookManager hookManager,
                            OffloadStore offloadStore, int toolResultEvictionChars,
                            long toolExecutionTimeoutMillis, ToolRetryPolicy retryPolicy) {
        this.toolMap = toolMap;
        this.objectMapper = objectMapper;
        this.askUserToolName = askUserToolName;
        this.hookManager = hookManager;
        this.offloadStore = offloadStore;
        this.toolResultEvictionChars = toolResultEvictionChars;
        this.toolExecutionTimeoutMillis = toolExecutionTimeoutMillis;
        this.retryPolicy = retryPolicy != null ? retryPolicy : ToolRetryPolicy.DISABLED;
    }

    /**
     * 当前生效的重试策略。
     */
    public ToolRetryPolicy retryPolicy() {
        return retryPolicy;
    }

    /**
     * 当前生效的工具执行超时阈值（毫秒）。0 表示未启用。
     */
    public long toolExecutionTimeoutMillis() {
        return toolExecutionTimeoutMillis;
    }

    /**
     * 执行单个工具调用（非流式路径，sink 和 runtimeCtx 为 null）。
     */
    public ToolExecutionResult executeSingleTool(AssistantMessage.ToolCall toolCall, RunnableParams params) {
        return executeSingleTool(toolCall, params, null, null);
    }

    /**
     * 执行单个工具调用。
     *
     * @param toolCall   工具调用信息
     * @param params     调用参数
     * @param sink       事件 Sink（流式路径不为 null，非流式路径为 null）
     * @param runtimeCtx 当前调用的运行时上下文（null 时不触发 Hook）
     */
    public ToolExecutionResult executeSingleTool(AssistantMessage.ToolCall toolCall, RunnableParams params,
                                                  Sinks.Many<AgentStreamEvent> sink,
                                                  AgentRuntimeContext runtimeCtx) {
        return executeSingleTool(toolCall, params, sink, runtimeCtx, null);
    }

    public ToolExecutionResult executeSingleTool(AssistantMessage.ToolCall toolCall, RunnableParams params,
                                                  Sinks.Many<AgentStreamEvent> sink,
                                                  AgentRuntimeContext runtimeCtx,
                                                  PauseState childSnapshot) {
        String toolName = toolCall.name();
        String argsJson = toolCall.arguments();
        long toolStart = System.currentTimeMillis();

        // 无参数工具：LLM 可能返回 null 或空字符串，默认为空 JSON 对象
        if (argsJson == null || argsJson.isBlank()) {
            argsJson = "{}";
        }

        ToolCallback callback = toolMap.get(toolName);

        if (callback == null) {
            String notFound = "不存在名为 '" + toolName + "' 的工具";
            traceToolSpan(runtimeCtx, toolCall, argsJson, null, false,
                    System.currentTimeMillis() - toolStart, notFound);
            return errorResult(toolName, notFound);
        }
        // 先按工具的 inputSchema 过滤，只注入该工具真实声明的字段（避免 MCP 服务端严格校验报错）
        argsJson = replaceToolParams(callback, argsJson, params);

        log.debug("Executing tool: {} with args: {}", toolName, argsJson);

        String effectiveArgs = argsJson;
        ToolContext toolContext = buildToolContext(params, sink, runtimeCtx, toolCall.id(), childSnapshot);

        if (runtimeCtx != null && !hookManager.isEmpty()) {
            BeforeToolExecutionEvent event = new BeforeToolExecutionEvent(
                    runtimeCtx, toolName, toolCall.id(), argsJson, toolContext);
            BeforeToolExecutionEvent processed = hookManager.fireEvent(event);
            effectiveArgs = processed.getArguments();
            toolContext = processed.getToolContext();
        }

        // Hook 处理后、工具执行前发射 ToolStart（携带 post-hook 入参，与工具真实执行一致）
        if (sink != null) {
            sink.tryEmitNext(new AgentStreamEvent.ToolStart(toolName, toolCall.id(), effectiveArgs));
        }

        // 幂等工具的失败重试（指数退避）。非幂等工具的 maxRetries 视为 0 —— 重复执行会产生副作用。
        int maxAttempts = retryPolicy.isRetryable(toolName) ? retryPolicy.maxRetries() + 1 : 1;
        Exception lastError = null;
        Object result = null;

        for (int attempt = 1; attempt <= maxAttempts; attempt++) {
            try {
                result = callback.call(effectiveArgs, toolContext);
                lastError = null;
                break;
            } catch (Exception e) {
                lastError = e;
                if (attempt < maxAttempts) {
                    long backoff = retryPolicy.backoffMillis(attempt);
                    log.warn("[ToolRetry] Tool '{}' failed (attempt {}/{}), retrying in {} ms: {}",
                            toolName, attempt, maxAttempts, backoff, e.getMessage());
                    if (backoff > 0 && !sleepQuietly(backoff)) {
                        // 等待被中断 —— 不再重试，直接以当前错误收场
                        break;
                    }
                } else {
                    log.error("Tool '{}' execution failed: {}", toolName, e.getMessage(), e);
                }
            }
        }

        if (lastError != null) {
            String hint = buildErrorHint(toolName, lastError);
            traceToolSpan(runtimeCtx, toolCall, effectiveArgs, null, false,
                    System.currentTimeMillis() - toolStart, hint);
            return errorResult(toolName, hint);
        }

        String rawResult = result != null ? result.toString() : "{}";
        // 空/空白结果在协议层是非法的 tool content，兜底为明确占位，避免下一轮 LLM 调用 400
        if (rawResult.isBlank()) {
            rawResult = "（工具无返回内容）";
        }
        traceToolSpan(runtimeCtx, toolCall, effectiveArgs, rawResult, true,
                System.currentTimeMillis() - toolStart, null);
        // 超长工具结果源头卸载：offload 全文，上下文只留首尾预览 + context_reload 提示（trace 已记录完整结果）
        String contextResult = evictIfNeeded(toolName, toolCall.id(), rawResult, params, runtimeCtx);
        return new ToolExecutionResult(contextResult, true);
    }

    /**
     * 退避等待。中断时返回 {@code false}（表示等待被打断，调用方应停止重试）。
     */
    private boolean sleepQuietly(long millis) {
        try {
            Thread.sleep(millis);
            return true;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    /**
     * 工具结果源头卸载：单条结果超过阈值时 offload 全文，上下文只留首尾预览 + context_reload 提示。
     * 与 ContextCompactor 正交——压缩管「深」（消息累积），这里管「宽」（单条超大）。
     * 仅在 trace 记录完整输出之后调用，审计链路保留完整结果。
     */
    private String evictIfNeeded(String toolName, String toolCallId, String rawResult,
                                 RunnableParams params, AgentRuntimeContext runtimeCtx) {
        if (toolResultEvictionChars <= 0 || EVICTION_EXCLUDED_TOOLS.contains(toolName)
                || rawResult == null || rawResult.length() <= toolResultEvictionChars) {
            return rawResult;
        }
        int total = rawResult.length();
        int preview = Math.min(TOOL_RESULT_PREVIEW_CHARS, total / 2);

        String uuid = null;
        if (offloadStore != null) {
            String conversationId = params != null ? params.getConversationId() : null;
            String userId = params != null ? params.getUserId() : null;
            long sessionId = runtimeCtx != null ? runtimeCtx.getSessionId() : 0L;
            if (conversationId != null) {
                Message original = ToolResponseMessage.builder()
                        .responses(List.of(new ToolResponseMessage.ToolResponse(toolCallId, toolName, rawResult)))
                        .build();
                uuid = offloadStore.offload(conversationId, sessionId, userId, original);
            }
        }

        String head = rawResult.substring(0, preview);
        String tail = rawResult.substring(total - preview);
        String placeholder;
        if (uuid != null) {
            placeholder = "[工具结果过大，已卸载] tool=" + toolName + "，原文 " + total + " 字符，已 offload（uuid="
                    + uuid + "）。如需完整内容，调用 context_reload(uuid=\"" + uuid + "\") 分页取回。\n\n"
                    + "== 开头 " + preview + " 字符 ==\n" + head
                    + "\n\n... 中间 " + (total - 2 * preview) + " 字符省略 ...\n\n"
                    + "== 结尾 " + preview + " 字符 ==\n" + tail;
        } else {
            placeholder = "[工具结果过大，已截断] tool=" + toolName + "，原文 " + total + " 字符（offload 不可用，全文未保留）。\n\n"
                    + "== 开头 " + preview + " 字符 ==\n" + head
                    + "\n\n... 中间 " + (total - 2 * preview) + " 字符省略 ...\n\n"
                    + "== 结尾 " + preview + " 字符 ==\n" + tail;
        }

        log.info("[ToolResultEviction] 工具结果过大已卸载: tool={}, chars={} -> {} (head+tail 各 {}), offloadUuid={}",
                toolName, total, placeholder.length(), preview, uuid);
        return placeholder;
    }

    /**
     * 写入工具执行 Span（TOOL trace）。在 {@link #executeSingleTool} 唯一汇聚点调用，
     * 同步/异步路径、工具不存在、执行异常均覆盖；round 取当前运行时轮次（即发起调用的 LLM 轮次）。
     * trace 未启用（TraceManager 为 null）或非流式路径（runtimeCtx 为 null）时静默跳过。
     */
    private void traceToolSpan(AgentRuntimeContext runtimeCtx, AssistantMessage.ToolCall toolCall,
                               String arguments, String result, boolean success,
                               long durationMs, String errorMessage) {
        if (runtimeCtx == null || runtimeCtx.getTraceManager() == null) {
            return;
        }
        runtimeCtx.getTraceManager().traceTool(
                runtimeCtx.getTotalRounds(), toolCall.name(), toolCall.id(),
                arguments, result, success, durationMs, errorMessage);
    }

    /**
     * 执行非拦截的工具调用（拦截的由 resume 处理）。
     */
    public void executeNonPendingTools(List<AssistantMessage.ToolCall> allToolCalls,
                                       List<PendingToolCall> pending,
                                       List<Message> messages,
                                       RunnableParams params,
                                       AgentRuntimeContext runtimeCtx) {
        Set<String> pendingIds = new HashSet<>();
        for (PendingToolCall ptc : pending) {
            pendingIds.add(ptc.id());
        }

        for (AssistantMessage.ToolCall tc : allToolCalls) {
            if (!pendingIds.contains(tc.id())) {
                ToolExecutionResult result = executeSingleTool(tc, params, null, runtimeCtx);
                List<Message> collected = collectToolCallMessages(tc, result);
                messages.addAll(collected);
                if (runtimeCtx != null) {
                    runtimeCtx.appendOriginalMessages(collected);
                }
            }
        }
    }

    /**
     * 异步执行工具调用（保证顺序）。
     * 多个工具并发执行，但结果按原始 toolCalls 顺序添加到 messages。
     */
    public void executeToolCallsAsync(Sinks.Many<AgentStreamEvent> sink,
                                      List<AssistantMessage.ToolCall> toolCalls,
                                      List<Message> messages,
                                      RunnableParams params,
                                      AgentRuntimeContext runtimeCtx,
                                      Runnable onComplete) {
        executeToolCallsAsync(sink, toolCalls, null, messages, params, runtimeCtx, onComplete);
    }

    /**
     * 异步执行工具调用（保证顺序），支持按 toolCallId 携带子 Agent 快照（恢复续跑时使用）。
     */
    public void executeToolCallsAsync(Sinks.Many<AgentStreamEvent> sink,
                                      List<AssistantMessage.ToolCall> toolCalls,
                                      Map<String, PauseState> childSnapshots,
                                      List<Message> messages,
                                      RunnableParams params,
                                      AgentRuntimeContext runtimeCtx,
                                      Runnable onComplete) {
        int total = toolCalls.size();
        if (total == 0) {
            onComplete.run();
            return;
        }
        AtomicInteger completedCount = new AtomicInteger(0);

        // 每个工具一个「结算闸门」：CAS 保证无论正常结束还是超时看门狗先到，
        // 都只有一方能写入 results/execDetails，避免同一 tool_call 出现两条 tool 响应。
        AtomicIntegerArray settled = new AtomicIntegerArray(total);
        // 收尾闸门：保证 onComplete 恰好触发一次（正常完成与超时兜底都可能抢到）
        AtomicBoolean finalized = new AtomicBoolean(false);
        // 各工具的起始时刻（看门狗据此计算截止时刻）
        long[] toolStarts = new long[total];
        // 结果槽位改为 AtomicReference 数组：普通 ArrayList 的并发 set(index, x) 不保证
        // 跨线程可见性 —— 赢得 finalized CAS 的线程可能读到 null（其他线程刚写入但未同步）。
        // AtomicReference 的写是 volatile 写，读是 volatile 读，跨线程可见性由 JMM 保证。
        AtomicReference<List<Message>>[] resultSlots = new AtomicReference[total];
        AtomicReference<ToolExecDetail>[] detailSlots = new AtomicReference[total];
        for (int i = 0; i < total; i++) {
            resultSlots[i] = new AtomicReference<>();
            detailSlots[i] = new AtomicReference<>();
        }

        for (int i = 0; i < toolCalls.size(); i++) {
            final int index = i;
            AssistantMessage.ToolCall tc = toolCalls.get(i);
            toolStarts[index] = System.currentTimeMillis();

            Schedulers.boundedElastic().schedule(() -> {
                long toolStart = System.currentTimeMillis();
                try {
                    PauseState child = childSnapshots != null ? childSnapshots.get(tc.id()) : null;
                    ToolExecutionResult toolResult = executeSingleTool(tc, params, sink, runtimeCtx, child);
                    settle(index, settled, completedCount, finalized, resultSlots, detailSlots, tc,
                            collectToolCallMessages(tc, toolResult), toolResult.rawResult(),
                            toolResult.success(), null,
                            System.currentTimeMillis() - toolStart,
                            messages, runtimeCtx, sink, onComplete);
                } catch (Exception ex) {
                    log.error("Unexpected error in tool execution: {} - {}", tc.name(), ex.getMessage());
                    settle(index, settled, completedCount, finalized, resultSlots, detailSlots, tc,
                            collectToolCallErrorMessages(tc, ex), null, false, ex,
                            System.currentTimeMillis() - toolStart,
                            messages, runtimeCtx, sink, onComplete);
                }
            });

            // 超时看门狗：工具卡死时替它结算，保证消息链不悬空、Agent 循环能收敛
            if (toolExecutionTimeoutMillis > 0) {
                scheduleTimeoutWatchdog(index, settled, completedCount, finalized, resultSlots, detailSlots,
                        tc, toolStarts[index], messages, runtimeCtx, sink, onComplete);
            }
        }
    }

    /**
     * 单个工具的结算：CAS 保证「正常结束」与「超时看门狗」只有一方生效。
     *
     * <p>只有抢到闸门的一方才会推进 {@code completedCount} —— 这样每个工具
     * 恰好贡献一次计数，无论它是被正常完成还是被超时兜底结算。</p>
     */
    private void settle(int index, AtomicIntegerArray settled,
                        AtomicInteger completedCount, AtomicBoolean finalized,
                        AtomicReference<List<Message>>[] resultSlots,
                        AtomicReference<ToolExecDetail>[] detailSlots,
                        AssistantMessage.ToolCall tc, List<Message> collected,
                        String rawResult, boolean success, Exception error, long durationMs,
                        List<Message> messages, AgentRuntimeContext runtimeCtx,
                        Sinks.Many<AgentStreamEvent> sink, Runnable onComplete) {
        if (settled.getAndIncrement(index) != 0) {
            // 超时看门狗已先一步结算 —— 丢弃本次结果，避免同一 tool_call 产生两条响应
            log.warn("[ToolTimeout] Tool '{}' completed after timeout settlement, result discarded",
                    tc.name());
            return;
        }
        resultSlots[index].set(collected);
        detailSlots[index].set(new ToolExecDetail(tc, rawResult, success, error, durationMs));
        finishIfAllDone(completedCount, finalized, total(resultSlots), resultSlots, detailSlots, messages,
                runtimeCtx, sink, onComplete);
    }

    /**
     * 超时看门狗：到达阈值仍未结算时，写入一条「超时失败」占位 ToolResponse。
     *
     * <p>超时本身是<b>可观测的失败</b>，不能伪装成成功：占位结果明确告知 LLM
     * 该工具超时未完成，LLM 可据此改用其他工具或向用户说明。</p>
     *
     * <p>关键：看门狗结算后同样会推进完成计数并触发收尾 ——
     * 否则工具真卡死（线程永不返回）时，{@code onComplete} 永远不会触发，
     * Agent 循环依旧会挂死，超时保护就白做了。</p>
     */
    private void scheduleTimeoutWatchdog(int index, AtomicIntegerArray settled,
                                         AtomicInteger completedCount, AtomicBoolean finalized,
                                         AtomicReference<List<Message>>[] resultSlots,
                                         AtomicReference<ToolExecDetail>[] detailSlots,
                                         AssistantMessage.ToolCall tc, long toolStart,
                                         List<Message> messages, AgentRuntimeContext runtimeCtx,
                                         Sinks.Many<AgentStreamEvent> sink, Runnable onComplete) {
        long deadline = toolStart + toolExecutionTimeoutMillis;
        Schedulers.boundedElastic().schedule(() -> {
            long remaining = deadline - System.currentTimeMillis();
            if (remaining > 0) {
                // 提前唤醒（调度抖动）—— 按「剩余时间」重新排期，而不是再等一个完整周期。
                // 若按完整周期重排，实际超时点会漂移到 2 倍阈值，超时保护就形同虚设。
                rescheduleTimeoutWatchdog(index, settled, completedCount, finalized, resultSlots, detailSlots,
                        tc, deadline, remaining, messages, runtimeCtx, sink, onComplete);
                return;
            }
            if (settled.getAndIncrement(index) != 0) {
                // 工具已正常结束
                return;
            }
            String message = tc.name() + " 工具执行超时（超过 " + toolExecutionTimeoutMillis
                    + " 毫秒未返回），已终止等待。请评估是否改用其他方式获取结果。";
            log.warn("[ToolTimeout] {}", message);

            Message placeholder = ToolResponseMessage.builder()
                    .responses(List.of(new ToolResponseMessage.ToolResponse(
                            tc.id(), tc.name(), message)))
                    .build();
            resultSlots[index].set(List.of(placeholder));
            detailSlots[index].set(new ToolExecDetail(tc, message, false,
                    new ToolExecutionTimeoutException(tc.name(), toolExecutionTimeoutMillis),
                    toolExecutionTimeoutMillis));

            finishIfAllDone(completedCount, finalized, total(resultSlots), resultSlots, detailSlots, messages,
                    runtimeCtx, sink, onComplete);
        }, toolExecutionTimeoutMillis, java.util.concurrent.TimeUnit.MILLISECONDS);
    }

    /**
     * 看门狗提前醒来后的重排期：按剩余时间重新调度，保证实际超时点不漂移。
     */
    private void rescheduleTimeoutWatchdog(int index, AtomicIntegerArray settled,
                                           AtomicInteger completedCount, AtomicBoolean finalized,
                                           AtomicReference<List<Message>>[] resultSlots,
                                           AtomicReference<ToolExecDetail>[] detailSlots,
                                           AssistantMessage.ToolCall tc, long deadline, long remaining,
                                           List<Message> messages, AgentRuntimeContext runtimeCtx,
                                           Sinks.Many<AgentStreamEvent> sink, Runnable onComplete) {
        Schedulers.boundedElastic().schedule(() -> {
            long left = deadline - System.currentTimeMillis();
            if (left > 0) {
                rescheduleTimeoutWatchdog(index, settled, completedCount, finalized, resultSlots, detailSlots,
                        tc, deadline, left, messages, runtimeCtx, sink, onComplete);
                return;
            }
            if (settled.getAndIncrement(index) != 0) {
                return;
            }
            String message = tc.name() + " 工具执行超时（超过 " + toolExecutionTimeoutMillis
                    + " 毫秒未返回），已终止等待。请评估是否改用其他方式获取结果。";
            log.warn("[ToolTimeout] {}", message);

            Message placeholder = ToolResponseMessage.builder()
                    .responses(List.of(new ToolResponseMessage.ToolResponse(
                            tc.id(), tc.name(), message)))
                    .build();
            resultSlots[index].set(List.of(placeholder));
            detailSlots[index].set(new ToolExecDetail(tc, message, false,
                    new ToolExecutionTimeoutException(tc.name(), toolExecutionTimeoutMillis),
                    toolExecutionTimeoutMillis));

            finishIfAllDone(completedCount, finalized, total(resultSlots), resultSlots, detailSlots, messages,
                    runtimeCtx, sink, onComplete);
        }, Math.max(1L, remaining), java.util.concurrent.TimeUnit.MILLISECONDS);
    }

    /**
     * 全部工具结算后收尾：按原始顺序追加消息、发射 ToolEnd 事件、触发 onComplete。
     *
     * <p>{@code finalized} 的 CAS 保证收尾恰好执行一次 —— 正常路径与超时兜底路径
     * 可能同时到达终点，必须去重，否则消息链会被追加两次。</p>
     */
    private void finishIfAllDone(AtomicInteger completedCount, AtomicBoolean finalized, int total,
                                 AtomicReference<List<Message>>[] resultSlots,
                                 AtomicReference<ToolExecDetail>[] detailSlots,
                                 List<Message> messages, AgentRuntimeContext runtimeCtx,
                                 Sinks.Many<AgentStreamEvent> sink, Runnable onComplete) {
        int completed = completedCount.incrementAndGet();
        if (completed < total) {
            return;
        }
        if (!finalized.compareAndSet(false, true)) {
            // 已有人完成收尾
            return;
        }
        // 与中断回调互斥，避免中断补占位与工具结果双写消息链
        synchronized (messages) {
            appendResultsInOrder(resultSlots, messages);
            if (runtimeCtx != null) {
                for (AtomicReference<List<Message>> slot : resultSlots) {
                    List<Message> result = slot.get();
                    if (result != null) {
                        runtimeCtx.appendOriginalMessages(result);
                    }
                }
            }
        }

        for (AtomicReference<ToolExecDetail> slot : detailSlots) {
            ToolExecDetail detail = slot.get();
            if (detail == null) {
                continue;
            }
            if (detail.success()) {
                sink.tryEmitNext(new AgentStreamEvent.ToolEnd(
                        detail.toolCall.name(), detail.toolCall.id(), detail.rawResult));
            } else {
                // 失败（含超时）同样要发 ToolEnd —— 前端需要知道该工具已结束（失败态），
                // 否则会一直等待一个永远不会到来的事件
                sink.tryEmitNext(new AgentStreamEvent.ToolEnd(
                        detail.toolCall.name(), detail.toolCall.id(), detail.rawResult));
            }

            // 无论成败都触发 AfterToolExecutionEvent，success 必须如实反映执行结果 ——
            // 否则下游 Hook（阶段输出、审计、统计）会把失败当成成功。
            if (runtimeCtx != null && !hookManager.isEmpty()) {
                hookManager.fireEvent(new AfterToolExecutionEvent(
                        runtimeCtx,
                        detail.toolCall.name(),
                        detail.toolCall.id(),
                        detail.toolCall.arguments(),
                        detail.rawResult,
                        detail.success(),
                        detail.durationMs));
            }
        }

        onComplete.run();
    }

    /**
     * 工具总数（结果槽位数组长度即总数）。
     */
    private int total(AtomicReference<List<Message>>[] resultSlots) {
        return resultSlots.length;
    }

    /**
     * 解析 USER_INTERRUPT 中断恢复时的工具结果。
     *
     * <p>与 {@link #resolveResumeToolResult}（HITL 路径）不同：
     * <ul>
     *   <li>已知工具：直接重新执行，拿真实 ToolResponse</li>
     *   <li>外部工具（MCP 等）：注入占位 ToolResponse，引导 LLM 重新调用</li>
     * </ul>
     */
    public String resolveInterruptToolResult(PendingToolCall ptc,
                                             AssistantMessage.ToolCall toolCall,
                                             RunnableParams params) {
        if (toolMap.containsKey(ptc.name())) {
            ToolExecutionResult result = executeSingleTool(toolCall, params);
            return result.rawResult();
        }
        return "[工具执行被用户中断，请重新调用 " + ptc.name() + " 工具]";
    }

    /**
     * 解析恢复执行时工具调用的结果。
     */
    public String resolveResumeToolResult(PendingToolCall ptc,
                                          AssistantMessage.ToolCall toolCall,
                                          Map<String, String> toolResults,
                                          RunnableParams params) {
        // 用户输入工具：用户回答即工具结果，不需要执行
        if (askUserToolName != null && askUserToolName.equals(ptc.name())) {
            return toolResults.getOrDefault(ptc.id(), "");
        }
        String userResponse = toolResults.getOrDefault(ptc.id(), "");
        // 用户拒绝：不执行工具
        if (!isApproved(userResponse)) {
            return ptc.name() + " 工具被用户拒绝执行：" + userResponse;
        }
        // 用户确认：实际执行
        if (toolMap.containsKey(ptc.name())) {
            ToolExecutionResult result = executeSingleTool(toolCall, params);
            return result.rawResult();
        }
        return userResponse;
    }

    // ==================== 消息组装 ====================

    public void addToolCallMessages(AssistantMessage.ToolCall toolCall,
                                    ToolExecutionResult result,
                                    List<Message> messages) {
        addNormalToolMessage(toolCall, result.rawResult(), messages);
    }

    public void addNormalToolMessage(AssistantMessage.ToolCall toolCall,
                                     String rawResult, List<Message> messages) {
        ToolResponseMessage.ToolResponse tr = new ToolResponseMessage.ToolResponse(
                toolCall.id(), toolCall.name(), rawResult);
        messages.add(ToolResponseMessage.builder()
                .responses(List.of(tr))
                .build());
    }

    /**
     * 闭合链尾未响应的 toolCall：中断/HITL 暂停落库前调用，
     * 为最后一个 assistant(tool_calls) 中缺失响应的调用补占位 ToolResponse，
     * 保证落库消息链满足每个 tool_call 必跟 tool 响应的协议。
     * 快照已在此之前落库，占位不会进入暂停快照（恢复时按快照自行补工具结果）。
     */
    public void closeDanglingToolCalls(List<Message> messages, AgentRuntimeContext runtimeCtx) {
        // 从链尾跳过连续的 ToolResponse，定位待闭合的 assistant(tool_calls)
        int idx = messages.size() - 1;
        while (idx >= 0 && messages.get(idx) instanceof ToolResponseMessage) {
            idx--;
        }
        if (idx < 0 || !(messages.get(idx) instanceof AssistantMessage am)
                || am.getToolCalls() == null || am.getToolCalls().isEmpty()) {
            return;
        }
        // 已响应的 tool_call_id（含中断瞬间恰好执行完成的工具，此时不补占位）
        Set<String> responded = new HashSet<>();
        for (int i = idx + 1; i < messages.size(); i++) {
            for (ToolResponseMessage.ToolResponse tr : ((ToolResponseMessage) messages.get(i)).getResponses()) {
                responded.add(tr.id());
            }
        }
        for (AssistantMessage.ToolCall tc : am.getToolCalls()) {
            if (responded.contains(tc.id())) {
                continue;
            }
            Message placeholder = ToolResponseMessage.builder()
                    .responses(List.of(new ToolResponseMessage.ToolResponse(
                            tc.id(), tc.name(),
                            PromptConstants.buildInterruptPlaceholderMessage(tc.name(), tc.arguments()))))
                    .build();
            messages.add(placeholder);
            if (runtimeCtx != null) {
                runtimeCtx.appendOriginalMessage(placeholder);
            }
        }
    }

    public List<Message> collectToolCallMessages(AssistantMessage.ToolCall toolCall,
                                                 ToolExecutionResult result) {
        List<Message> collected = new ArrayList<>();
        addToolCallMessages(toolCall, result, collected);
        return collected;
    }

    public List<Message> collectToolCallErrorMessages(AssistantMessage.ToolCall toolCall,
                                                      Exception ex) {
        log.error("Unexpected error in tool execution: {} - {}", toolCall.name(), ex.getMessage());
        ToolExecutionResult errorResult = errorResult(toolCall.name(), "内部错误：" + ex.getMessage());
        List<Message> collected = new ArrayList<>();
        addNormalToolMessage(toolCall, errorResult.rawResult(), collected);
        return collected;
    }

    private void appendResultsInOrder(AtomicReference<List<Message>>[] resultSlots, List<Message> messages) {
        for (AtomicReference<List<Message>> slot : resultSlots) {
            List<Message> result = slot.get();
            if (result != null) {
                messages.addAll(result);
            }
        }
    }

    // ==================== 参数替换 ====================

    /**
     * 把 RunnableParams.toolParams 合并进 LLM 生成的工具调用 args，**仅注入工具 inputSchema 真实声明的字段**。
     * <p>
     * 三种情况都覆盖：
     * <ul>
     *   <li>LLM 漏掉 {@code userId} → 增量补上（避免 LLM 偶发漏字段导致工具收到 null）</li>
     *   <li>LLM 乱填 {@code "userId":"xxx"} → 覆盖为真值（框架参数不该信 LLM）</li>
     *   <li>LLM 传了旧版占位值 {@code "userId":"default"} → 同样覆盖为真值</li>
     * </ul>
     * 用 JSON merge 而非正则替换：能正确处理非 String 类型（Number/Boolean），
     * 且不依赖 LLM 是否在 args 里写了字段名。
     * <p>
     * <b>白名单过滤</b>：本地 {@code @Tool} 注解工具（MethodToolCallback）会忽略未知字段，
     * 但 MCP 工具走远程 JSON-RPC，服务端常严格校验（如 Tavily 用 Pydantic，多字段即报
     * {@code unexpected_keyword_argument}）。因此从 callback 的 inputSchema 读出合法参数名清单，
     * 只注入该工具声明的字段，未声明的跳过。
     */
    private String replaceToolParams(ToolCallback callback, String argsJson, RunnableParams params) {
        if (params == null || params.getToolParams() == null || params.getToolParams().isEmpty()) {
            return argsJson;
        }
        if (argsJson == null || argsJson.isBlank()) {
            return argsJson;
        }

        Set<String> accepted = getAcceptedParamNames(callback);
        if (accepted.isEmpty()) {
            // 拿不到 schema（异常或无 properties）→ 保守起见不注入，避免污染 MCP 严格校验工具
            log.debug("工具 {} 的 inputSchema 无 properties，跳过 toolParams 注入", callback.getToolDefinition().name());
            return argsJson;
        }

        try {
            Map<String, Object> args = objectMapper.readValue(argsJson,
                    new TypeReference<Map<String, Object>>() {});
            for (Map.Entry<String, Object> entry : params.getToolParams().entrySet()) {
                if (accepted.contains(entry.getKey())) {
                    args.put(entry.getKey(), entry.getValue());
                } else {
                    log.debug("工具 {} 不接受参数 {}，跳过注入", callback.getToolDefinition().name(), entry.getKey());
                }
            }
            return objectMapper.writeValueAsString(args);
        } catch (Exception e) {
            log.error("替换工具参数失败（argsJson 不是合法 JSON，原样返回）: {}", argsJson, e);
            return argsJson;
        }
    }

    /**
     * 从 ToolCallback 的 inputSchema 读出合法参数名集合。
     * schema 形如 {"type":"object","properties":{"sql":{...},"userId":{...}}}。
     */
    private Set<String> getAcceptedParamNames(ToolCallback callback) {
        try {
            String schemaJson = callback.getToolDefinition().inputSchema();
            if (schemaJson == null || schemaJson.isBlank()) {
                return Set.of();
            }
            Map<String, Object> schema = objectMapper.readValue(schemaJson,
                    new TypeReference<Map<String, Object>>() {});
            Object properties = schema.get("properties");
            if (!(properties instanceof Map<?, ?> map)) {
                return Set.of();
            }
            Set<String> names = new HashSet<>(map.size());
            for (Object k : map.keySet()) {
                if (k != null) {
                    names.add(k.toString());
                }
            }
            return names;
        } catch (Exception e) {
            log.warn("解析工具 {} inputSchema 失败，跳过 toolParams 注入: {}",
                    callback.getToolDefinition().name(), e.getMessage());
            return Set.of();
        }
    }

    // ==================== 辅助方法 ====================

    private ToolContext buildToolContext(RunnableParams params, Sinks.Many<AgentStreamEvent> sink,
                                          AgentRuntimeContext runtimeCtx, String toolCallId,
                                          PauseState childSnapshot) {
        Map<String, Object> context = new HashMap<>();
        if (params != null) {
            if (params.getUserId() != null) {
                context.put("userId", params.getUserId());
            }
            if (params.getConversationId() != null) {
                context.put("conversationId", params.getConversationId());
            }
            context.put("runnableParams", params);
        }
        if (sink != null) {
            context.put("eventSink", sink);
        }
        if (runtimeCtx != null) {
            if (runtimeCtx.getSessionId() > 0) {
                context.put("parentSessionId", String.valueOf(runtimeCtx.getSessionId()));
            }
            if (runtimeCtx.getExecutionBackend() != null) {
                context.put(com.agentx.ai.core.sandbox.SandboxToolContexts.EXECUTION_BACKEND_KEY,
                        runtimeCtx.getExecutionBackend());
            } else if (runtimeCtx.isSandboxFailed()) {
                // 严格模式下沙箱获取失败：注入占位后端，拒绝降级到宿主机执行
                context.put(com.agentx.ai.core.sandbox.SandboxToolContexts.EXECUTION_BACKEND_KEY,
                        com.agentx.ai.core.sandbox.UnavailableExecutionBackend.INSTANCE);
            }
        }
        if (toolCallId != null) {
            context.put("parentToolCallId", toolCallId);
        }
        if (childSnapshot != null) {
            context.put("subAgentChildSnapshot", childSnapshot);
        }
        return new ToolContext(context);
    }

    private String buildErrorHint(String toolName, Exception e) {
        if (e.getCause() instanceof JsonProcessingException
                || e instanceof JsonProcessingException) {
            return toolName + " 工具调用失败：参数 JSON 解析错误，可能是参数过长被截断。"
                    + "请尝试缩短参数或拆分为多步操作。";
        }
        return toolName + " 工具调用失败：" + e.getMessage();
    }

    private ToolExecutionResult errorResult(String toolName, String errorMessage) {
        try {
            Map<String, String> errorMap = new HashMap<>();
            errorMap.put("error", errorMessage);
            errorMap.put("tool", toolName);
            return new ToolExecutionResult(objectMapper.writeValueAsString(errorMap), false);
        } catch (JsonProcessingException ex) {
            return new ToolExecutionResult("{\"error\":\"" + errorMessage + "\"}", false);
        }
    }

    private boolean isApproved(String userResponse) {
        if (userResponse == null || userResponse.isBlank()) {
            return false;
        }
        return APPROVAL_KEYWORDS.contains(userResponse.trim().toLowerCase());
    }

    /**
     * 校验并修复工具调用参数。
     * 如果某个 tool call 的 arguments 不是合法 JSON，替换为 {@code {}}，避免后续 API 调用 400。
     * 全部合法时原样返回传入列表。
     */
    public List<AssistantMessage.ToolCall> sanitizeToolCalls(List<AssistantMessage.ToolCall> toolCalls) {
        boolean needsFix = false;
        for (AssistantMessage.ToolCall tc : toolCalls) {
            String args = tc.arguments();
            if (args != null && !args.isBlank() && !isValidJson(args)) {
                needsFix = true;
                break;
            }
        }
        if (!needsFix) {
            return toolCalls;
        }

        List<AssistantMessage.ToolCall> fixed = new ArrayList<>(toolCalls.size());
        for (AssistantMessage.ToolCall tc : toolCalls) {
            String args = tc.arguments();
            if (args == null || args.isBlank() || isValidJson(args)) {
                fixed.add(tc);
            } else {
                log.warn("工具 '{}' 的 arguments 不是合法 JSON，已替换为空对象: {}", tc.name(), args);
                fixed.add(new AssistantMessage.ToolCall(tc.id(), tc.type(), tc.name(), "{}"));
            }
        }
        return fixed;
    }

    private boolean isValidJson(String json) {
        try {
            JSON.parse(json);
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    // ==================== 内部记录 ====================

    /**
     * 单个工具的执行结果。
     *
     * @param rawResult 原始结果文本（已按需做源头卸载）
     * @param success   是否执行成功。工具抛异常被内部兜底为错误 JSON 时为 {@code false} ——
     *                  调用方需要据此判断成败，不能只看出参文本。
     */
    record ToolExecutionResult(String rawResult, boolean success) {
    }

    /**
     * 单个工具的执行明细。
     *
     * @param toolCall   对应的工具调用
     * @param rawResult  原始结果文本
     * @param success    是否执行成功（工具抛异常或超时为 false）
     * @param error      异常信息（成功时为 null；工具内部失败时为 null 但 success=false）
     * @param durationMs 耗时（毫秒）
     */
    record ToolExecDetail(AssistantMessage.ToolCall toolCall, String rawResult, boolean success,
                          Exception error, long durationMs) {
    }
}
