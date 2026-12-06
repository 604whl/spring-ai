package com.agentx.ai.core.context.compress;

import java.util.List;

/**
 * 一次压缩尝试的完整结果。
 *
 * <p>描述压缩器的<b>终态</b>，用于回答线上排查最常问的两个问题：</p>
 * <ol>
 *   <li>「为什么上下文没被压缩？」→ {@link #status()} 为 {@link Status#SKIPPED}，
 *       看 {@link #gateReason()} 与 {@link #decisions()}；</li>
 *   <li>「压缩是不是彻底失败了？」→ {@link #status()} 为 {@link Status#FAILED}，
 *       看 {@link #decisions()} 中每个策略的失败原因。</li>
 * </ol>
 *
 * <p><b>这是上游缺失的能力</b>：原实现里，策略链全部失败时只有一行
 * {@code log.warn}，线上没有任何信号 —— 上下文会静默膨胀直到撑爆 token 预算。</p>
 *
 * @param status         压缩终态
 * @param gateReason     未进入策略链的原因（仅 {@link Status#SKIPPED} 且门禁未过时非 null）
 * @param decisions      每个策略的判定结果（按执行顺序）
 * @param triggeredBy    触发压缩的策略名（仅 {@link Status#TRIGGERED} 时非 null）
 * @param beforeTokens   压缩前估算 token 数
 * @param afterTokens    压缩后估算 token 数
 * @param beforeMessages 压缩前消息数
 * @param afterMessages  压缩后消息数
 * @param durationMs     压缩耗时（毫秒）
 *
 * @author agentx-practice
 */
public record CompactionResult(
        Status status,
        String gateReason,
        List<CompactionDecision> decisions,
        String triggeredBy,
        int beforeTokens,
        int afterTokens,
        int beforeMessages,
        int afterMessages,
        long durationMs) {

    /**
     * 压缩终态。
     */
    public enum Status {
        /** 压缩成功：某个策略触发了压缩。 */
        TRIGGERED,
        /** 未压缩：外层门禁未通过，或所有策略都判定跳过。 */
        SKIPPED,
        /** 压缩彻底失败：所有策略都抛异常。 */
        FAILED
    }

    /**
     * 是否发生压缩。
     */
    public boolean compressed() {
        return status == Status.TRIGGERED;
    }

    /**
     * 是否所有策略都失败。
     */
    public boolean allStrategiesFailed() {
        return status == Status.FAILED;
    }

    /**
     * 被跳过的策略数。
     */
    public int skippedCount() {
        return countOutcome(CompactionDecision.Outcome.SKIPPED);
    }

    /**
     * 失败的策略数。
     */
    public int failedCount() {
        return countOutcome(CompactionDecision.Outcome.FAILED);
    }

    private int countOutcome(CompactionDecision.Outcome outcome) {
        int count = 0;
        for (CompactionDecision decision : decisions) {
            if (decision.outcome() == outcome) {
                count++;
            }
        }
        return count;
    }

    /**
     * 序列化为可读的 JSON 片段（写入 trace 的 input_data）。
     */
    public String toJson() {
        StringBuilder sb = new StringBuilder();
        sb.append('{');
        sb.append("\"status\":\"").append(status).append('"');
        if (gateReason != null) {
            sb.append(",\"gateReason\":\"").append(escape(gateReason)).append('"');
        }
        if (triggeredBy != null) {
            sb.append(",\"triggeredBy\":\"").append(escape(triggeredBy)).append('"');
        }
        sb.append(",\"beforeTokens\":").append(beforeTokens);
        sb.append(",\"afterTokens\":").append(afterTokens);
        sb.append(",\"beforeMessages\":").append(beforeMessages);
        sb.append(",\"afterMessages\":").append(afterMessages);
        sb.append(",\"durationMs\":").append(durationMs);
        sb.append(",\"decisions\":[");
        for (int i = 0; i < decisions.size(); i++) {
            if (i > 0) {
                sb.append(',');
            }
            CompactionDecision decision = decisions.get(i);
            sb.append("{\"strategy\":\"").append(escape(decision.strategyName()))
                    .append("\",\"outcome\":\"").append(decision.outcome()).append('"');
            if (decision.detail() != null) {
                sb.append(",\"detail\":\"").append(escape(decision.detail())).append('"');
            }
            sb.append('}');
        }
        sb.append("]}");
        return sb.toString();
    }

    private static String escape(String value) {
        if (value == null) {
            return "";
        }
        return value.replace("\\", "\\\\").replace("\"", "\\\"")
                .replace("\n", " ").replace("\r", " ").replace("\t", " ");
    }
}
