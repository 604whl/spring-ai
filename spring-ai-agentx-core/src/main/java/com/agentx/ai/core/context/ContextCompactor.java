package com.agentx.ai.core.context;

import com.agentx.ai.core.context.compress.CompactionDecision;
import com.agentx.ai.core.context.compress.CompactionResult;
import com.agentx.ai.core.context.compress.CompactionTracer;
import com.agentx.ai.core.context.compress.CompressionContext;
import com.agentx.ai.core.context.compress.CompressionStrategy;
import com.agentx.ai.core.context.compress.LlmSummarizer;
import com.agentx.ai.core.context.compress.OffloadStore;
import com.agentx.ai.core.memory.store.SessionMessageStore;
import com.agentx.ai.core.trace.TraceManager;
import io.micrometer.tracing.Tracer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.model.ChatModel;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

/**
 * 上下文压缩器（v1.0.2 重构为责任链入口）。
 * 每轮 LLM 调用前由 AgentLoopExecutor 调用，按策略链顺序尝试压缩。
 * 第一个返回 true 的策略终止链，压缩结果同步覆盖到 working_messages。
 *
 * @author bigchui
 */
public class ContextCompactor {

    private static final Logger log = LoggerFactory.getLogger(ContextCompactor.class);

    private final ContextPolicy policy;
    private final ChatModel chatModel;
    private final OffloadStore offloadStore;
    private final SessionMessageStore sessionMessageStore;
    private final List<CompressionStrategy> strategies;
    private final LlmSummarizer summarizer;
    private final String agentKey;
    private final CompactionTracer tracer;

    public ContextCompactor(ContextPolicy policy, ChatModel chatModel,
                            OffloadStore offloadStore, SessionMessageStore sessionMessageStore,
                            List<CompressionStrategy> strategies, LlmSummarizer summarizer,
                            String agentKey, Tracer otelTracer) {
        this.policy = policy;
        this.chatModel = chatModel;
        this.offloadStore = offloadStore;
        this.sessionMessageStore = sessionMessageStore;
        this.strategies = strategies != null ? strategies : new ArrayList<>();
        this.summarizer = summarizer;
        this.agentKey = agentKey != null ? agentKey : "master";
        this.tracer = new CompactionTracer(otelTracer);
    }

    /**
     * 主入口：执行策略链。任一策略返回 true 则终止并持久化 working_messages。
     */
    public void compact(List<Message> messages, String query,
                        String conversationId, long sessionId, String userId,
                        int round, TraceManager traceManager) {
        compact(messages, query, conversationId, sessionId, userId, round, traceManager, null);
    }
    /**
     * 主入口：执行策略链，并输出本次压缩的完整判定结果。
     *
     * <p>相比原实现新增两处可观测性：</p>
     * <ul>
     *   <li><b>策略链判定明细</b> —— 每个策略是「跳过 / 触发 / 失败」都被记录下来，
     *       线上可回答「为什么这次没压缩」；</li>
     *   <li><b>全失败终态</b> —— 所有策略都抛异常时，产出 {@link CompactionResult.Status#FAILED}
     *       终态并接入 trace，原实现仅有一行 {@code log.warn}，线上无任何信号。</li>
     * </ul>
     *
     * @param resultSink 压缩结果回调（可为 null）。用于把判定明细投递给调用方 / 测试断言。
     */
    public void compact(List<Message> messages, String query,
                        String conversationId, long sessionId, String userId,
                        int round, TraceManager traceManager,
                        Consumer<CompactionResult> resultSink) {
        if (messages == null || messages.size() <= 2) {
            CompactionResult result = new CompactionResult(CompactionResult.Status.SKIPPED,
                    "消息数不足（<= 2），无需压缩", List.of(), null,
                    0, 0, messages == null ? 0 : messages.size(),
                    messages == null ? 0 : messages.size(), 0);
            recordSkipped(traceManager, round, "GATE", result);
            emit(resultSink, result);
            return;
        }
        if (strategies.isEmpty()) {
            CompactionResult result = new CompactionResult(CompactionResult.Status.SKIPPED,
                    "策略链为空", List.of(), null,
                    0, 0, messages.size(), messages.size(), 0);
            recordSkipped(traceManager, round, "NO_STRATEGY", result);
            emit(resultSink, result);
            return;
        }
        if (!outerGatePassed(messages)) {
            CompactionResult result = new CompactionResult(CompactionResult.Status.SKIPPED,
                    "外层门禁未通过（消息数与 token 数均未超阈值）", List.of(), null,
                    0, 0, messages.size(), messages.size(), 0);
            recordSkipped(traceManager, round, "GATE", result);
            emit(resultSink, result);
            return;
        }

        int beforeTokens = TokenEstimator.estimateTokens(messages);
        int beforeMessages = messages.size();

        CompressionContext ctx = new CompressionContext(
                messages, query, conversationId, sessionId, userId,
                policy, chatModel, offloadStore);

        long startTime = System.currentTimeMillis();
        List<CompactionDecision> decisions = new ArrayList<>();
        for (CompressionStrategy strategy : strategies) {
            try {
                if (strategy.tryCompress(ctx)) {
                    decisions.add(CompactionDecision.triggered(strategy.name()));
                    int afterTokens = TokenEstimator.estimateTokens(messages);
                    int afterMessages = messages.size();
                    long durationMs = System.currentTimeMillis() - startTime;
                    log.info("[ContextCompactor] {} triggered compression: messages={} -> {}, tokens={} -> {}",
                            strategy.name(), beforeMessages, afterMessages, beforeTokens, afterTokens);
                    persistWorkingMessages(conversationId, sessionId, userId, messages);
                    tracer.record(traceManager, round, strategy.name(),
                            beforeTokens, afterTokens, beforeMessages, afterMessages,
                            ctx.getSummaryPromptTokens(), ctx.getSummaryCompletionTokens(), summarizer,
                            durationMs);
                    emit(resultSink, new CompactionResult(CompactionResult.Status.TRIGGERED, null,
                            List.copyOf(decisions), strategy.name(),
                            beforeTokens, afterTokens, beforeMessages, afterMessages, durationMs));
                    return;
                }
                decisions.add(CompactionDecision.skipped(strategy.name()));
            } catch (Exception e) {
                log.warn("[ContextCompactor] {} failed, continuing chain: {}",
                        strategy.name(), e.getMessage());
                decisions.add(CompactionDecision.failed(strategy.name(), e.getMessage()));
            }
        }

        // 所有策略都跑完，没有任何一个触发压缩
        long durationMs = System.currentTimeMillis() - startTime;
        int afterTokens = TokenEstimator.estimateTokens(messages);
        boolean allFailed = !decisions.isEmpty()
                && decisions.stream().allMatch(d -> d.outcome() == CompactionDecision.Outcome.FAILED);
        CompactionResult.Status status = allFailed
                ? CompactionResult.Status.FAILED
                : CompactionResult.Status.SKIPPED;
        String gateReason = allFailed
                ? "所有压缩策略均执行失败，上下文未压缩（存在撑爆 token 预算的风险）"
                : "所有压缩策略均判定跳过，上下文未压缩";

        if (allFailed) {
            // 全失败是异常终态：原实现只有 log.warn，线上没有任何信号
            log.error("[ContextCompactor] COMPACT_FAILED: all {} compression strategies failed. "
                    + "Context will keep growing and may exceed the token budget. failures={}",
                    decisions.size(), decisions.stream()
                            .map(d -> d.strategyName() + ":" + d.detail()).toList());
        }

        CompactionResult result = new CompactionResult(status, gateReason, List.copyOf(decisions), null,
                beforeTokens, afterTokens, beforeMessages, messages.size(), durationMs);
        // 「全部失败」与「全部跳过」都要写 trace —— 前者是必须告警的异常终态，
        // 后者是「为什么没压缩」最常见的答案
        recordSkipped(traceManager, round, allFailed ? "ALL_FAILED" : "ALL_SKIPPED", result);
        emit(resultSink, result);
    }

    /**
     * 把「压缩未发生」写入 trace —— 让「为什么上下文没被压缩」在线上可追溯。
     *
     * <p>原实现里这三种情况（门禁未过 / 全部跳过 / 全部失败）只有一行日志，
     * trace 表里查不到任何记录，排查时只能靠猜。</p>
     */
    private void recordSkipped(TraceManager traceManager, int round, String strategy,
                               CompactionResult result) {
        if (traceManager == null) {
            return;
        }
        try {
            traceManager.traceCompactionSkipped(round, strategy, result.gateReason(), result.toJson(),
                    result.durationMs());
        } catch (Exception e) {
            log.warn("[ContextCompactor] Failed to record skipped compaction trace: {}", e.getMessage());
        }
    }

    private void emit(Consumer<CompactionResult> sink, CompactionResult result) {
        if (sink != null) {
            sink.accept(result);
        }
    }

    /**
     * 兼容入口：未提供 conversationId 时不持久化。
     */
    public void compact(List<Message> messages, String query) {
        compact(messages, query, null, 0L, null, 0, null);
    }

    public void compact(List<Message> messages) {
        compact(messages, null, null, 0L, null, 0, null);
    }

    /**
     * 外层门禁：消息数或 token 超限才进入策略链。
     * 对齐 AgentScope：使用独立 msgThreshold + tokenThreshold；lastKeep 只负责保护尾部，不参与触发。
     */
    private boolean outerGatePassed(List<Message> messages) {
        if (messages.size() >= policy.msgThreshold()) {
            return true;
        }
        int estimatedTokens = TokenEstimator.estimateTokens(messages);
        return estimatedTokens >= policy.tokenThreshold();
    }

    /**
     * 压缩发生时把当前 messages 视图覆盖写到 working_messages。
     */
    private void persistWorkingMessages(String conversationId, long sessionId, String userId, List<Message> messages) {
        if (conversationId == null || sessionMessageStore == null) {
            return;
        }
        try {
            sessionMessageStore.replaceMessages(
                    conversationId, agentKey, sessionId, userId, "working_messages", messages,
                    null, null, LocalDateTime.now());
        } catch (Exception e) {
            log.warn("[ContextCompactor] Failed to persist working_messages: {}", e.getMessage());
        }
    }

    public List<CompressionStrategy> strategies() {
        return strategies;
    }
}
