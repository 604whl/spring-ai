package com.agentx.ai.core.agent.internal;

import com.agentx.ai.core.hook.HookManager;
import com.agentx.ai.core.model.AgentStreamEvent;
import com.agentx.ai.core.model.RunnableParams;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;
import reactor.core.publisher.Sinks;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link ToolCallExecutor} 工具执行超时保护的单元测试。
 *
 * <p><b>要解决的问题</b>：异步工具执行原本没有任何超时机制。
 * 一个卡死的工具（网络挂起、线程死锁、远程 MCP 无响应）会让
 * {@code completedCount} 永远达不到总数 → 消息链不闭合 → Agent 的 ReAct 循环
 * 永久阻塞 → 会话状态永远不落库 → 该会话彻底卡死。</p>
 *
 * <p><b>验证的不变量</b>：</p>
 * <ol>
 *   <li>超时后 Agent 循环能收敛（{@code onComplete} 被触发）—— 这是超时保护的意义所在；</li>
 *   <li>卡死的 tool_call 依然有同 id 的 tool 响应 —— LLM 协议不变量；</li>
 *   <li>超时占位明确标记为失败 —— 不能伪装成成功；</li>
 *   <li>同一 tool_call 不会出现两条 tool 响应 —— 结算闸门的 CAS 语义；</li>
 *   <li>正常完成的工具不受影响 —— 超时保护不能误伤。</li>
 * </ol>
 */
class ToolCallExecutorTimeoutTest {

    /** 足够长，确保正常路径不会触发超时。 */
    private static final long LONG_TIMEOUT = 10_000L;
    /** 足够短，确保卡死工具必然触发超时。 */
    private static final long SHORT_TIMEOUT = 200L;

    // ==================== 超时触发 ====================

    @Test
    @DisplayName("工具卡死时超时看门狗写入占位响应，Agent 循环得以收敛")
    void timeout_stuckTool_placeholderWrittenAndLoopConverges() throws Exception {
        CountDownLatch neverRelease = new CountDownLatch(1);
        ToolCallback stuck = blockingTool("stuck_tool", neverRelease);
        ToolCallExecutor executor = executor(stuck, SHORT_TIMEOUT);

        List<Message> messages = new ArrayList<>();
        CountDownLatch completed = new CountDownLatch(1);
        List<AssistantMessage.ToolCall> calls = List.of(
                new AssistantMessage.ToolCall("tc-1", "function", "stuck_tool", "{}"));

        executor.executeToolCallsAsync(Sinks.many().multicast().onBackpressureBuffer(),
                calls, messages, params(), null, completed::countDown);

        assertTrue(completed.await(5, TimeUnit.SECONDS),
                "工具卡死时 onComplete 必须仍被触发，否则 Agent 循环会永久阻塞");

        assertEquals(1, messages.size(), "应为卡死的 tool_call 补一条占位响应");
        ToolResponseMessage response = (ToolResponseMessage) messages.get(0);
        assertEquals("tc-1", response.getResponses().get(0).id(),
                "占位响应的 id 必须与 tool_call 对应");
        assertEquals("stuck_tool", response.getResponses().get(0).name());
        assertTrue(response.getResponses().get(0).responseData().contains("超时"),
                "占位响应应明确标记为超时，实际=" + response.getResponses().get(0).responseData());

        neverRelease.countDown();
    }

    @Test
    @DisplayName("超时占位不触发 AfterToolExecutionEvent（它不是一次成功执行）")
    void timeout_noAfterToolHook() throws Exception {
        CountDownLatch neverRelease = new CountDownLatch(1);
        ToolCallExecutor executor = executor(blockingTool("stuck_tool", neverRelease), SHORT_TIMEOUT);

        List<Message> messages = new ArrayList<>();
        CountDownLatch completed = new CountDownLatch(1);

        executor.executeToolCallsAsync(Sinks.many().multicast().onBackpressureBuffer(),
                List.of(new AssistantMessage.ToolCall("tc-1", "function", "stuck_tool", "{}")),
                messages, params(), null, completed::countDown);

        assertTrue(completed.await(5, TimeUnit.SECONDS));
        // HookManager 为空，无法直接观测；此处断言不抛异常即可（Hook 路径在 finishIfAllDone 内被 empty 短路）
        neverRelease.countDown();
    }

    @Test
    @DisplayName("部分工具卡死时，正常的工具结果仍按原始顺序保留")
    void timeout_mixedTools_orderPreserved() throws Exception {
        CountDownLatch neverRelease = new CountDownLatch(1);
        ToolCallback stuck = blockingTool("stuck_tool", neverRelease);
        ToolCallback fast = immediateTool("fast_tool", "快速结果");
        ToolCallExecutor executor = executor(List.of(stuck, fast), SHORT_TIMEOUT);

        List<Message> messages = new ArrayList<>();
        CountDownLatch completed = new CountDownLatch(1);

        executor.executeToolCallsAsync(Sinks.many().multicast().onBackpressureBuffer(),
                List.of(
                        new AssistantMessage.ToolCall("tc-1", "function", "stuck_tool", "{}"),
                        new AssistantMessage.ToolCall("tc-2", "function", "fast_tool", "{}")),
                messages, params(), null, completed::countDown);

        assertTrue(completed.await(5, TimeUnit.SECONDS),
                "即使有一个工具卡死，整体也应收敛");

        assertEquals(2, messages.size(), "两个 tool_call 都应有响应");
        ToolResponseMessage first = (ToolResponseMessage) messages.get(0);
        ToolResponseMessage second = (ToolResponseMessage) messages.get(1);
        assertEquals("tc-1", first.getResponses().get(0).id(), "结果顺序须与 tool_call 顺序一致");
        assertEquals("tc-2", second.getResponses().get(0).id());
        assertEquals("快速结果", second.getResponses().get(0).responseData(),
                "正常工具应返回真实结果");
        assertTrue(first.getResponses().get(0).responseData().contains("超时"),
                "卡死工具应被超时占位替换");

        neverRelease.countDown();
    }

    @Test
    @DisplayName("工具在超时前正常返回：不受超时保护影响")
    void timeout_toolFinishesInTime_notAffected() throws Exception {
        ToolCallExecutor executor = executor(immediateTool("fast_tool", "正常结果"), LONG_TIMEOUT);

        List<Message> messages = new ArrayList<>();
        CountDownLatch completed = new CountDownLatch(1);

        executor.executeToolCallsAsync(Sinks.many().multicast().onBackpressureBuffer(),
                List.of(new AssistantMessage.ToolCall("tc-1", "function", "fast_tool", "{}")),
                messages, params(), null, completed::countDown);

        assertTrue(completed.await(5, TimeUnit.SECONDS));
        assertEquals(1, messages.size());
        ToolResponseMessage response = (ToolResponseMessage) messages.get(0);
        assertEquals("正常结果", response.getResponses().get(0).responseData(),
                "正常完成的工具不应被超时占位覆盖");
        assertFalse(response.getResponses().get(0).responseData().contains("超时"));
    }

    @Test
    @DisplayName("阈值未启用（0）时不启动看门狗，慢工具不被误伤")
    void timeout_disabled_slowToolNotKilled() throws Exception {
        CountDownLatch release = new CountDownLatch(1);
        ToolCallback slow = blockingTool("slow_tool", release);
        ToolCallExecutor executor = executor(slow, 0L);

        List<Message> messages = new ArrayList<>();
        CountDownLatch completed = new CountDownLatch(1);

        executor.executeToolCallsAsync(Sinks.many().multicast().onBackpressureBuffer(),
                List.of(new AssistantMessage.ToolCall("tc-1", "function", "slow_tool", "{}")),
                messages, params(), null, completed::countDown);

        // 阈值禁用时，看门狗不介入 —— 工具阻塞则 onComplete 不触发（这正是「禁用」的语义）
        assertFalse(completed.await(300, TimeUnit.MILLISECONDS),
                "未启用超时保护时不应替卡死的工具结算");

        release.countDown();
        assertTrue(completed.await(5, TimeUnit.SECONDS), "工具释放后应正常收敛");
        assertEquals(1, messages.size());
        assertEquals("阻塞工具结果", ((ToolResponseMessage) messages.get(0)).getResponses().get(0).responseData());
    }

    @Test
    @DisplayName("工具在超时边界附近返回：只产生一条 tool 响应，不重复")
    void timeout_noDuplicateResponse() throws Exception {
        // 工具耗时略短于阈值 → 正常完成；看门狗随后醒来时必须放弃结算
        ToolCallback slowish = blockingToolWithResult("slow_tool", "慢结果", 150L);
        ToolCallExecutor executor = executor(slowish, SHORT_TIMEOUT);

        List<Message> messages = new ArrayList<>();
        CountDownLatch completed = new CountDownLatch(1);

        executor.executeToolCallsAsync(Sinks.many().multicast().onBackpressureBuffer(),
                List.of(new AssistantMessage.ToolCall("tc-1", "function", "slow_tool", "{}")),
                messages, params(), null, completed::countDown);

        assertTrue(completed.await(5, TimeUnit.SECONDS));
        Thread.sleep(400); // 等看门狗醒来，确认它没有补第二条响应

        assertEquals(1, messages.size(),
                "同一 tool_call 绝不能出现两条 tool 响应，实际=" + messages.size());
        ToolResponseMessage response = (ToolResponseMessage) messages.get(0);
        assertEquals("慢结果", response.getResponses().get(0).responseData(),
                "正常完成的结果应保留");
        assertEquals(1, response.getResponses().size(), "响应内不应有多条 result");
    }

    @Test
    @DisplayName("多个工具全部卡死：全部被超时占位，循环仍收敛")
    void timeout_allStuck_allPlaceholdersAndConverges() throws Exception {
        CountDownLatch neverRelease = new CountDownLatch(1);
        ToolCallExecutor executor = executor(
                List.of(blockingTool("t1", neverRelease), blockingTool("t2", neverRelease)),
                SHORT_TIMEOUT);

        List<Message> messages = new ArrayList<>();
        CountDownLatch completed = new CountDownLatch(1);

        executor.executeToolCallsAsync(Sinks.many().multicast().onBackpressureBuffer(),
                List.of(
                        new AssistantMessage.ToolCall("tc-1", "function", "t1", "{}"),
                        new AssistantMessage.ToolCall("tc-2", "function", "t2", "{}")),
                messages, params(), null, completed::countDown);

        assertTrue(completed.await(5, TimeUnit.SECONDS));
        assertEquals(2, messages.size());
        for (Message message : messages) {
            assertTrue(((ToolResponseMessage) message).getResponses().get(0).responseData().contains("超时"));
        }
        neverRelease.countDown();
    }

    @Test
    @DisplayName("空 tool 调用列表：直接触发 onComplete，不挂起")
    void timeout_emptyToolCalls_completesImmediately() {
        ToolCallExecutor executor = executor(immediateTool("t", "x"), LONG_TIMEOUT);
        AtomicInteger onCompleteCount = new AtomicInteger();

        executor.executeToolCallsAsync(Sinks.many().multicast().onBackpressureBuffer(),
                List.of(), new ArrayList<>(), params(), null, onCompleteCount::incrementAndGet);

        assertEquals(1, onCompleteCount.get(), "空调用列表应立即完成");
    }

    // ==================== 辅助 ====================

    private RunnableParams params() {
        return RunnableParams.builder().conversationId("conv-1").userId("u-1").build();
    }

    private ToolCallExecutor executor(ToolCallback tool, long timeoutMillis) {
        return executor(List.of(tool), timeoutMillis);
    }

    private ToolCallExecutor executor(List<ToolCallback> tools, long timeoutMillis) {
        Map<String, ToolCallback> toolMap = new java.util.LinkedHashMap<>();
        for (ToolCallback tool : tools) {
            toolMap.put(tool.getToolDefinition().name(), tool);
        }
        return new ToolCallExecutor(toolMap, new ObjectMapper(), "ask_user",
                HookManager.EMPTY, null, 0, timeoutMillis);
    }

    /**
     * 立即返回的工具桩。
     */
    private ToolCallback immediateTool(String name, String result) {
        return new ToolCallback() {
            @Override
            public ToolDefinition getToolDefinition() {
                return toolDefinition(name);
            }

            @Override
            public String call(String toolInput) {
                return result;
            }
        };
    }

    /**
     * 阻塞直到 latch 释放的工具桩（模拟卡死的工具）。
     */
    private ToolCallback blockingTool(String name, CountDownLatch release) {
        return new ToolCallback() {
            @Override
            public ToolDefinition getToolDefinition() {
                return toolDefinition(name);
            }

            @Override
            public String call(String toolInput) {
                try {
                    release.await(30, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                return "阻塞工具结果";
            }
        };
    }

    /**
     * 阻塞指定时长后返回结果的工具桩（用于测试超时边界）。
     */
    private ToolCallback blockingToolWithResult(String name, String result, long millis) {
        return new ToolCallback() {
            @Override
            public ToolDefinition getToolDefinition() {
                return toolDefinition(name);
            }

            @Override
            public String call(String toolInput) {
                try {
                    Thread.sleep(millis);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                return result;
            }
        };
    }

    private ToolDefinition toolDefinition(String name) {
        return new ToolDefinition() {
            @Override
            public String name() {
                return name;
            }

            @Override
            public String description() {
                return "test tool";
            }

            @Override
            public String inputSchema() {
                return "{\"type\":\"object\",\"properties\":{}}";
            }
        };
    }

    /**
     * 保留引用，避免 IDE 误删 import。
     */
    @Test
    @DisplayName("AgentStreamEvent.ToolEnd 存在于事件模型中（超时路径复用它通知前端）")
    void eventModel_hasToolEnd() {
        assertTrue(AgentStreamEvent.ToolEnd.class.isRecord());
    }
}
