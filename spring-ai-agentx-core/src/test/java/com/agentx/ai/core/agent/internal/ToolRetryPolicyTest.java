package com.agentx.ai.core.agent.internal;

import com.agentx.ai.core.hook.HookManager;
import com.agentx.ai.core.model.RunnableParams;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link ToolRetryPolicy} 工具失败重试策略的单元测试（T2.5）。
 *
 * <p><b>要验证的两条核心语义</b>：</p>
 * <ol>
 *   <li><b>幂等工具失败会重试</b> —— 只读工具（读文件 / grep / 列目录）遇到瞬时抖动时，
 *       应该自动重试而不是让整轮推理作废；</li>
 *   <li><b>非幂等工具绝不重试</b> —— 写文件 / 执行 shell / 提交订单这类工具重试会产生
 *       <b>重复副作用</b>，宁可失败也不能重试。</li>
 * </ol>
 *
 * <p>第二个语义比第一个更重要：前者是「少损失一次机会」，后者是「多执行一次副作用」。
 * 因此测试用例的权重刻意偏向<b>不该重试的场景</b>。</p>
 */
class ToolRetryPolicyTest {

    // ==================== 幂等判定 ====================

    @Test
    @DisplayName("默认策略不启用重试")
    void policy_defaultDisabled() {
        assertFalse(ToolRetryPolicy.DISABLED.enabled());
        assertEquals(0, ToolRetryPolicy.DISABLED.maxRetries());
    }

    @Test
    @DisplayName("未启用重试时，任何工具都不可重试")
    void policy_disabled_nothingRetryable() {
        ToolRetryPolicy policy = ToolRetryPolicy.builder().maxRetries(3).build();
        policy = withMaxRetriesZero(policy);

        assertFalse(policy.enabled());
        assertFalse(policy.isRetryable("read_file"));
        assertFalse(policy.isRetryable("write_file"));
    }

    @Test
    @DisplayName("默认幂等名单含只读工具，不含写类工具")
    void policy_defaultIdempotentSet_coversReadOnlyTools() {
        ToolRetryPolicy policy = ToolRetryPolicy.builder().maxRetries(2).build();

        assertTrue(policy.isRetryable("read_file"), "读文件是只读的，应可重试");
        assertTrue(policy.isRetryable("grep"), "grep 是只读的，应可重试");
        assertTrue(policy.isRetryable("list_files"), "列目录是只读的，应可重试");
        assertTrue(policy.isRetryable("glob_files"), "glob 是只读的，应可重试");

        assertFalse(policy.isRetryable("write_file"), "写文件有副作用，绝不能重试");
        assertFalse(policy.isRetryable("edit_file"), "编辑文件有副作用，绝不能重试");
        assertFalse(policy.isRetryable("bash"), "执行命令有副作用，绝不能重试");
    }

    @Test
    @DisplayName("未在名单内的工具一律不可重试，即使策略已启用")
    void policy_unknownTool_notRetryable() {
        ToolRetryPolicy policy = ToolRetryPolicy.builder()
                .maxRetries(3)
                .idempotentTool("my_custom_tool")
                .build();

        assertTrue(policy.isRetryable("my_custom_tool"));
        assertFalse(policy.isRetryable("some_other_tool"));
        assertFalse(policy.isRetryable(null));
    }

    @Test
    @DisplayName("replaceIdempotentTools 覆盖默认名单（默认只读工具不再自动可重试）")
    void policy_replaceIdempotentTools_overridesDefaults() {
        ToolRetryPolicy policy = ToolRetryPolicy.builder()
                .maxRetries(3)
                .replaceIdempotentTools(List.of("only_this"))
                .build();

        assertTrue(policy.isRetryable("only_this"));
        assertFalse(policy.isRetryable("read_file"), "覆盖名单后 read_file 不再自动可重试");
    }

    @Test
    @DisplayName("幂等名单是只读快照，外部无法篡改")
    void policy_idempotentTools_immutableSnapshot() {
        ToolRetryPolicy policy = ToolRetryPolicy.builder()
                .maxRetries(1)
                .idempotentTool("a_tool")
                .build();

        try {
            policy.idempotentTools().add("injected_tool");
        } catch (UnsupportedOperationException expected) {
            // 预期行为：不可变集合
        }
        assertFalse(policy.isRetryable("injected_tool"),
                "外部修改名单不应影响策略的判定结果");
    }

    // ==================== 退避计算 ====================

    @Test
    @DisplayName("退避时长按指数增长")
    void policy_backoff_exponentialGrowth() {
        ToolRetryPolicy policy = ToolRetryPolicy.builder()
                .maxRetries(4)
                .initialBackoffMillis(100L)
                .backoffMultiplier(2.0d)
                .maxBackoffMillis(10_000L)
                .build();

        assertEquals(100L, policy.backoffMillis(1));
        assertEquals(200L, policy.backoffMillis(2));
        assertEquals(400L, policy.backoffMillis(3));
        assertEquals(800L, policy.backoffMillis(4));
    }

    @Test
    @DisplayName("退避时长受上限约束，不会无限增长")
    void policy_backoff_cappedByMax() {
        ToolRetryPolicy policy = ToolRetryPolicy.builder()
                .maxRetries(10)
                .initialBackoffMillis(1000L)
                .backoffMultiplier(10.0d)
                .maxBackoffMillis(5000L)
                .build();

        assertEquals(1000L, policy.backoffMillis(1));
        assertEquals(5000L, policy.backoffMillis(2), "第 2 次应被上限截断");
        assertEquals(5000L, policy.backoffMillis(9));
    }

    @Test
    @DisplayName("退避序号非法（<= 0）时返回 0")
    void policy_backoff_invalidAttemptReturnsZero() {
        ToolRetryPolicy policy = ToolRetryPolicy.builder().maxRetries(2).build();

        assertEquals(0L, policy.backoffMillis(0));
        assertEquals(0L, policy.backoffMillis(-1));
    }

    // ==================== 实际重试行为 ====================

    @Test
    @DisplayName("幂等工具执行失败时自动重试，最终成功后返回成功结果")
    void execute_idempotentToolFailsThenSucceeds_retriesAndSucceeds() {
        AtomicInteger attempts = new AtomicInteger();
        ToolCallback flaky = flakyTool("read_file", attempts, 2, "读到的内容");

        ToolCallExecutor executor = executor(List.of(flaky),
                ToolRetryPolicy.builder().maxRetries(3).initialBackoffMillis(10L).build());

        ToolCallExecutor.ToolExecutionResult result = executor.executeSingleTool(
                new AssistantMessage.ToolCall("tc-1", "function", "read_file", "{}"), params());

        assertEquals(3, attempts.get(), "前两次失败后应重试到第 3 次");
        assertTrue(result.success(), "重试后成功应上报成功");
        assertTrue(result.rawResult().contains("读到的内容"));
    }

    @Test
    @DisplayName("幂等工具持续失败时重试到上限后放弃")
    void execute_idempotentToolAlwaysFails_stopsAtMaxRetries() {
        AtomicInteger attempts = new AtomicInteger();
        ToolCallback alwaysFail = flakyTool("read_file", attempts, Integer.MAX_VALUE, null);

        ToolCallExecutor executor = executor(List.of(alwaysFail),
                ToolRetryPolicy.builder().maxRetries(2).initialBackoffMillis(10L).build());

        ToolCallExecutor.ToolExecutionResult result = executor.executeSingleTool(
                new AssistantMessage.ToolCall("tc-1", "function", "read_file", "{}"), params());

        assertEquals(3, attempts.get(), "首次执行 + 2 次重试");
        assertFalse(result.success(), "全部失败应上报失败");
        assertTrue(result.rawResult().contains("error"), "失败结果应带 error 字段，实际=" + result.rawResult());
    }

    @Test
    @DisplayName("非幂等工具失败时绝不重试（避免重复副作用）")
    void execute_nonIdempotentToolFails_neverRetries() {
        AtomicInteger attempts = new AtomicInteger();
        ToolCallback alwaysFail = flakyTool("write_file", attempts, Integer.MAX_VALUE, null);

        ToolCallExecutor executor = executor(List.of(alwaysFail),
                ToolRetryPolicy.builder().maxRetries(5).initialBackoffMillis(10L).build());

        ToolCallExecutor.ToolExecutionResult result = executor.executeSingleTool(
                new AssistantMessage.ToolCall("tc-1", "function", "write_file", "{}"), params());

        assertEquals(1, attempts.get(), "写文件有副作用，只应执行一次");
        assertFalse(result.success());
    }

    @Test
    @DisplayName("策略未启用时，幂等工具也不重试（默认行为不变）")
    void execute_retryDisabled_idempotentToolStillNotRetried() {
        AtomicInteger attempts = new AtomicInteger();
        ToolCallback alwaysFail = flakyTool("read_file", attempts, Integer.MAX_VALUE, null);

        ToolCallExecutor executor = executor(List.of(alwaysFail), ToolRetryPolicy.DISABLED);

        ToolCallExecutor.ToolExecutionResult result = executor.executeSingleTool(
                new AssistantMessage.ToolCall("tc-1", "function", "read_file", "{}"), params());

        assertEquals(1, attempts.get(), "默认不重试，行为与改造前一致");
        assertFalse(result.success());
    }

    @Test
    @DisplayName("显式加入幂等名单的自定义工具可重试")
    void execute_customIdempotentTool_retries() {
        AtomicInteger attempts = new AtomicInteger();
        ToolCallback flaky = flakyTool("my_search", attempts, 1, "搜索结果");

        ToolCallExecutor executor = executor(List.of(flaky),
                ToolRetryPolicy.builder()
                        .maxRetries(2)
                        .initialBackoffMillis(10L)
                        .idempotentTool("my_search")
                        .build());

        ToolCallExecutor.ToolExecutionResult result = executor.executeSingleTool(
                new AssistantMessage.ToolCall("tc-1", "function", "my_search", "{}"), params());

        assertEquals(2, attempts.get());
        assertTrue(result.success());
    }

    // ==================== 辅助 ====================

    private ToolRetryPolicy withMaxRetriesZero(ToolRetryPolicy ignored) {
        return ToolRetryPolicy.builder().maxRetries(0).build();
    }

    private RunnableParams params() {
        return RunnableParams.builder().conversationId("conv-1").userId("u-1").build();
    }

    private ToolCallExecutor executor(List<ToolCallback> tools, ToolRetryPolicy policy) {
        Map<String, ToolCallback> toolMap = new LinkedHashMap<>();
        for (ToolCallback tool : tools) {
            toolMap.put(tool.getToolDefinition().name(), tool);
        }
        return new ToolCallExecutor(toolMap, new ObjectMapper(), "ask_user",
                HookManager.EMPTY, null, 0, 0L, policy);
    }

    /**
     * 前 {@code failTimes} 次调用抛异常，之后返回 {@code result}。
     * {@code failTimes} 传 {@link Integer#MAX_VALUE} 表示永远失败。
     */
    private ToolCallback flakyTool(String name, AtomicInteger attempts, int failTimes, String result) {
        return new ToolCallback() {
            @Override
            public ToolDefinition getToolDefinition() {
                return toolDefinition(name);
            }

            @Override
            public String call(String toolInput) {
                int attempt = attempts.incrementAndGet();
                if (attempt <= failTimes) {
                    throw new IllegalStateException("第 " + attempt + " 次调用失败");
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
}
