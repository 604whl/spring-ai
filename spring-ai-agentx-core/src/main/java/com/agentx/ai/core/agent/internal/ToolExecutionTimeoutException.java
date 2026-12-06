package com.agentx.ai.core.agent.internal;

import java.util.concurrent.TimeoutException;

/**
 * 工具执行超时异常。
 *
 * <p>在工具执行超时保护中，用于标记「工具因超过阈值未返回而被看门狗结算」这一失败原因。
 * 与 {@link TimeoutException} 区分开：后者是 JDK 的通用超时异常，
 * 本类是框架语义的一部分 —— 它意味着<b>该工具调用已被终止</b>，而非仅仅是某次等待超时。</p>
 *
 * @author agentx-practice
 */
public class ToolExecutionTimeoutException extends TimeoutException {

    private final String toolName;
    private final long timeoutMillis;

    public ToolExecutionTimeoutException(String toolName, long timeoutMillis) {
        super("工具 '" + toolName + "' 执行超时（超过 " + timeoutMillis + " 毫秒未返回）");
        this.toolName = toolName;
        this.timeoutMillis = timeoutMillis;
    }

    public String getToolName() {
        return toolName;
    }

    public long getTimeoutMillis() {
        return timeoutMillis;
    }
}
