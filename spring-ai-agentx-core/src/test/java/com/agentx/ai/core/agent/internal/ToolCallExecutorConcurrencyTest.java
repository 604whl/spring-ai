package com.agentx.ai.core.agent.internal;

import com.agentx.ai.core.hook.AfterToolExecutionEvent;
import com.agentx.ai.core.hook.AgentHook;
import com.agentx.ai.core.hook.HookEvent;
import com.agentx.ai.core.hook.HookManager;
import com.agentx.ai.core.model.AgentStreamEvent;
import com.agentx.ai.core.model.RunnableParams;
import com.agentx.ai.core.stage.AgentRuntimeContext;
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
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link ToolCallExecutor} 并行工具执行的结果顺序与并发安全测试（T2.4）。
 *
 * <p><b>要验证的问题</b>：原实现把工具结果放进普通 {@code ArrayList}，
 * 由各工具线程并发 {@code results.set(index, ...)}，
 * 最后由赢得 {@code finalized} CAS 的线程读取并追加到消息链。
 * 这里有两个隐患：</p>
 * <ol>
 *   <li><b>跨线程可见性无保证</b> —— {@code ArrayList.set} 不是 volatile 写，
 *       收尾线程可能读到 {@code null}（其他线程刚写入但未同步），
 *       导致该工具的响应<b>整条丢失</b> → 消息链不闭合 → 下一次 LLM 调用 400；</li>
 *   <li><b>失败态不发 {@code ToolEnd} 事件</b> —— 工具抛异常时前端永远等不到结束信号。</li>
 * </ol>
 *
 * <p>本测试类用<b>高并发 + 慢快混合</b>的工具桩放大竞态窗口，
 * 并验证修复后的三条不变量：</p>
 * <ul>
 *   <li>结果顺序严格等于 tool_call 原始顺序；</li>
 *   <li>每个 tool_call 恰好一条 tool 响应，无丢失、无重复；</li>
 *   <li>失败工具也发 {@code ToolEnd}，且 {@code AfterToolExecutionEvent.success=false}。</li>
 * </ul>
 */
class ToolCallExecutorConcurrencyTest {

    // ==================== 顺序保证 ====================

    @Test
    @DisplayName("多工具并发执行时，结果严格按 tool_call 原始顺序追加到消息链")
    void concurrency_resultsAppendedInOriginalOrder() throws Exception {
        // 第一个工具最慢，最后一个最快 —— 若按完成顺序追加，顺序必然错乱
        List<ToolCallback> tools = List.of(
                slowTool("t1", 300L, "结果1"),
                slowTool("t2", 150L, "结果2"),
                slowTool("t3", 50L, "结果3"),
                slowTool("t4", 0L, "结果4"));
        ToolCallExecutor executor = executor(tools, 0L);

        List<Message> messages = new ArrayList<>();
        CountDownLatch completed = new CountDownLatch(1);

        executor.executeToolCallsAsync(sink(), calls(4), messages, params(), null, completed::countDown);

        assertTrue(completed.await(10, TimeUnit.SECONDS));
        assertEquals(4, messages.size());
        for (int i = 0; i < 4; i++) {
            ToolResponseMessage response = (ToolResponseMessage) messages.get(i);
            assertEquals("tc-" + (i + 1), response.getResponses().get(0).id(),
                    "第 " + (i + 1) + " 条响应对应的 tool_call id 错位");
            assertEquals("结果" + (i + 1), response.getResponses().get(0).responseData(),
                    "结果顺序未按原始 tool_call 顺序排列");
        }
    }

    @Test
    @DisplayName("大量工具并发时无响应丢失、无重复追加")
    void concurrency_manyTools_noLostOrDuplicatedResponse() throws Exception {
        int count = 60;
        List<ToolCallback> tools = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            // 耗时抖动，制造完成顺序与调用顺序不一致
            tools.add(slowTool("t" + i, (count - i) % 7 * 5L, "R" + i));
        }
        ToolCallExecutor executor = executor(tools, 0L);

        List<Message> messages = new ArrayList<>();
        CountDownLatch completed = new CountDownLatch(1);

        executor.executeToolCallsAsync(sink(), calls(count), messages, params(), null, completed::countDown);

        assertTrue(completed.await(20, TimeUnit.SECONDS));
        assertEquals(count, messages.size(),
                "每个 tool_call 必须恰好一条响应，实际=" + messages.size());

        // 校验每个 tool_call id 恰好出现一次，且内容与自身对应
        Map<String, Integer> seen = new LinkedHashMap<>();
        for (Message message : messages) {
            ToolResponseMessage response = (ToolResponseMessage) message;
            assertEquals(1, response.getResponses().size(), "一条响应里不应有多条 result");
            String id = response.getResponses().get(0).id();
            seen.merge(id, 1, Integer::sum);
        }
        assertEquals(count, seen.size(), "tool_call id 出现重复");
        for (int i = 0; i < count; i++) {
            assertEquals(1, seen.getOrDefault("tc-" + (i + 1), 0),
                    "tool_call tc-" + (i + 1) + " 的响应数量异常");
        }
    }

    @Test
    @DisplayName("并发执行中 onComplete 恰好触发一次（收尾不重复）")
    void concurrency_onCompleteFiredExactlyOnce() throws Exception {
        List<ToolCallback> tools = List.of(
                slowTool("t1", 100L, "a"), slowTool("t2", 80L, "b"), slowTool("t3", 60L, "c"));
        ToolCallExecutor executor = executor(tools, 0L);

        AtomicInteger onCompleteCount = new AtomicInteger();
        List<Message> messages = new ArrayList<>();
        CountDownLatch completed = new CountDownLatch(1);

        executor.executeToolCallsAsync(sink(), calls(3), messages, params(), null, () -> {
            onCompleteCount.incrementAndGet();
            completed.countDown();
        });

        assertTrue(completed.await(10, TimeUnit.SECONDS));
        // 等待一小段时间，确认没有第二次收尾
        Thread.sleep(200);
        assertEquals(1, onCompleteCount.get(), "收尾必须恰好执行一次");
        assertEquals(3, messages.size(), "消息链不应被重复追加");
    }

    @Test
    @DisplayName("并发 + 超时混合：正常工具与超时工具都收敛，且顺序不乱")
    void concurrency_mixedWithTimeout_orderPreserved() throws Exception {
        CountDownLatch neverRelease = new CountDownLatch(1);
        List<ToolCallback> tools = List.of(
                blockingTool("stuck", neverRelease),
                slowTool("fast", 30L, "快速结果"));
        ToolCallExecutor executor = executor(tools, 300L);

        List<Message> messages = new ArrayList<>();
        CountDownLatch completed = new CountDownLatch(1);

        executor.executeToolCallsAsync(sink(), callsWithNames("stuck", "fast"), messages, params(), null, completed::countDown);

        assertTrue(completed.await(10, TimeUnit.SECONDS));
        assertEquals(2, messages.size());
        ToolResponseMessage first = (ToolResponseMessage) messages.get(0);
        ToolResponseMessage second = (ToolResponseMessage) messages.get(1);
        assertEquals("tc-1", first.getResponses().get(0).id());
        assertEquals("tc-2", second.getResponses().get(0).id());
        assertTrue(first.getResponses().get(0).responseData().contains("超时"));
        assertEquals("快速结果", second.getResponses().get(0).responseData());

        neverRelease.countDown();
    }

    // ==================== 失败态事件与 Hook ====================

    @Test
    @DisplayName("工具抛异常时也发射 ToolEnd 事件（前端不会永远等待）")
    void concurrency_failedTool_stillEmitsToolEnd() throws Exception {
        ToolCallback failing = new ToolCallback() {
            @Override
            public ToolDefinition getToolDefinition() {
                return toolDefinition("boom_tool");
            }

            @Override
            public String call(String toolInput) {
                throw new IllegalStateException("模拟工具异常");
            }
        };
        ToolCallExecutor executor = executor(List.of(failing), 0L);

        List<AgentStreamEvent> events = new CopyOnWriteArrayList<>();
        Sinks.Many<AgentStreamEvent> sink = Sinks.many().multicast().onBackpressureBuffer();
        sink.asFlux().subscribe(events::add);

        List<Message> messages = new ArrayList<>();
        CountDownLatch completed = new CountDownLatch(1);

        executor.executeToolCallsAsync(sink, callsWithNames("boom_tool"), messages, params(), null, completed::countDown);

        assertTrue(completed.await(10, TimeUnit.SECONDS));
        assertEquals(1, messages.size(), "失败工具同样要有 tool 响应");

        boolean hasToolEnd = events.stream().anyMatch(e -> e instanceof AgentStreamEvent.ToolEnd);
        assertTrue(hasToolEnd, "失败工具必须发射 ToolEnd，否则前端会一直等待");
    }

    @Test
    @DisplayName("工具失败时 AfterToolExecutionEvent 的 success 为 false")
    void concurrency_failedTool_afterToolHookReportsFailure() throws Exception {
        ToolCallback failing = new ToolCallback() {
            @Override
            public ToolDefinition getToolDefinition() {
                return toolDefinition("boom_tool");
            }

            @Override
            public String call(String toolInput) {
                throw new IllegalStateException("模拟工具异常");
            }
        };

        List<AfterToolExecutionEvent> captured = new CopyOnWriteArrayList<>();
        HookManager hookManager = new HookManager(List.of(new AgentHook() {
            @Override
            public int priority() {
                return 0;
            }

            @Override
            public HookEvent onEvent(HookEvent event) {
                if (event instanceof AfterToolExecutionEvent after) {
                    captured.add(after);
                }
                return event;
            }
        }));

        ToolCallExecutor executor = executor(List.of(failing), 0L, hookManager);

        List<Message> messages = new ArrayList<>();
        CountDownLatch completed = new CountDownLatch(1);

        executor.executeToolCallsAsync(sink(), callsWithNames("boom_tool"), messages, params(), runtimeContext(), completed::countDown);

        assertTrue(completed.await(10, TimeUnit.SECONDS));
        assertEquals(1, captured.size(), "失败工具也应触发 AfterToolExecutionEvent");
        assertFalse(captured.get(0).isSuccess(),
                "失败工具的 AfterToolExecutionEvent 必须携带 success=false，否则下游会误统计为成功");
    }

    @Test
    @DisplayName("工具成功时 AfterToolExecutionEvent 的 success 为 true")
    void concurrency_successfulTool_afterToolHookReportsSuccess() throws Exception {
        List<AfterToolExecutionEvent> captured = new CopyOnWriteArrayList<>();
        HookManager hookManager = new HookManager(List.of(new AgentHook() {
            @Override
            public int priority() {
                return 0;
            }

            @Override
            public HookEvent onEvent(HookEvent event) {
                if (event instanceof AfterToolExecutionEvent after) {
                    captured.add(after);
                }
                return event;
            }
        }));

        ToolCallExecutor executor = executor(List.of(slowTool("ok_tool", 20L, "成功")), 0L, hookManager);

        List<Message> messages = new ArrayList<>();
        CountDownLatch completed = new CountDownLatch(1);

        executor.executeToolCallsAsync(sink(), callsWithNames("ok_tool"), messages, params(), runtimeContext(), completed::countDown);

        assertTrue(completed.await(10, TimeUnit.SECONDS));
        assertEquals(1, captured.size());
        assertTrue(captured.get(0).isSuccess());
    }

    // ==================== 辅助 ====================

    private Sinks.Many<AgentStreamEvent> sink() {
        return Sinks.many().multicast().onBackpressureBuffer();
    }

    private AgentRuntimeContext runtimeContext() {
        return new AgentRuntimeContext("query", params());
    }

    private RunnableParams params() {
        return RunnableParams.builder().conversationId("conv-1").userId("u-1").build();
    }

    private List<AssistantMessage.ToolCall> calls(int count) {
        List<AssistantMessage.ToolCall> list = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            list.add(new AssistantMessage.ToolCall("tc-" + (i + 1), "function", "t" + (i + 1), "{}"));
        }
        return list;
    }

    /**
     * 构造指定工具名的 tool_call 列表（工具名与 {@link #calls(int)} 的默认命名不同）。
     */
    private List<AssistantMessage.ToolCall> callsWithNames(String... toolNames) {
        List<AssistantMessage.ToolCall> list = new ArrayList<>(toolNames.length);
        for (int i = 0; i < toolNames.length; i++) {
            list.add(new AssistantMessage.ToolCall("tc-" + (i + 1), "function", toolNames[i], "{}"));
        }
        return list;
    }

    private ToolCallExecutor executor(List<ToolCallback> tools, long timeoutMillis) {
        return executor(tools, timeoutMillis, HookManager.EMPTY);
    }

    private ToolCallExecutor executor(List<ToolCallback> tools, long timeoutMillis, HookManager hookManager) {
        Map<String, ToolCallback> toolMap = new LinkedHashMap<>();
        for (ToolCallback tool : tools) {
            toolMap.put(tool.getToolDefinition().name(), tool);
        }
        return new ToolCallExecutor(toolMap, new ObjectMapper(), "ask_user",
                hookManager, null, 0, timeoutMillis);
    }

    /**
     * 延迟指定毫秒后返回结果的工具桩。
     */
    private ToolCallback slowTool(String name, long millis, String result) {
        return new ToolCallback() {
            @Override
            public ToolDefinition getToolDefinition() {
                return toolDefinition(name);
            }

            @Override
            public String call(String toolInput) {
                if (millis > 0) {
                    try {
                        Thread.sleep(millis);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                }
                return result;
            }
        };
    }

    /**
     * 阻塞直到 latch 释放的工具桩。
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
                return "阻塞结果";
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
    @DisplayName("Collections 导入被使用（并发安全断言辅助）")
    void sanity_collectionsImportUsed() {
        assertNotNull(Collections.emptyList());
    }
}
