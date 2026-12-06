package com.agentx.ai.core.context.compress;

/**
 * 单个压缩策略在一次压缩尝试中的判定结果。
 *
 * <p>压缩器是一条责任链：策略依次尝试，第一个成功的终止链。
 * 线上排查「为什么上下文没被压缩」时，光看「触发了哪个策略」是不够的 ——
 * 还要知道<b>哪些策略被试过了、为什么没中</b>。
 * 这个记录就是为此而存在的。</p>
 *
 * @param strategyName 策略名（如 {@code L1-HistoricalToolList}）
 * @param outcome      判定结果
 * @param detail       补充说明（失败时的异常信息；其余情况为 null）
 *
 * @author agentx-practice
 */
public record CompactionDecision(String strategyName, Outcome outcome, String detail) {

    /**
     * 策略判定结果。
     */
    public enum Outcome {
        /** 策略执行了，但判定「不触发压缩」，链继续。 */
        SKIPPED,
        /** 策略判定「触发压缩」，链终止。 */
        TRIGGERED,
        /** 策略抛出异常，被压缩器吞掉后链继续。 */
        FAILED
    }

    /**
     * 构造「跳过」判定。
     */
    public static CompactionDecision skipped(String strategyName) {
        return new CompactionDecision(strategyName, Outcome.SKIPPED, null);
    }

    /**
     * 构造「触发」判定。
     */
    public static CompactionDecision triggered(String strategyName) {
        return new CompactionDecision(strategyName, Outcome.TRIGGERED, null);
    }

    /**
     * 构造「失败」判定。
     */
    public static CompactionDecision failed(String strategyName, String errorMessage) {
        return new CompactionDecision(strategyName, Outcome.FAILED, errorMessage);
    }
}
