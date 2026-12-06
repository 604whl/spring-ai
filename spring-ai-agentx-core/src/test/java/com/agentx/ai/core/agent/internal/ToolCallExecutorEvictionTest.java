package com.agentx.ai.core.agent.internal;

import com.agentx.ai.core.context.compress.OffloadStore;
import com.agentx.ai.core.hook.HookManager;
import com.agentx.ai.core.model.RunnableParams;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link ToolCallExecutor} 的工具结果<b>源头卸载</b>单元测试。
 *
 * <p>卸载机制解决的是「单条结果过宽」的问题 —— 与 {@code ContextCompactor} 管「深」（消息累积）正交。
 * 一条 5 MB 的 {@code read_file} 结果即使只有一条消息，也会直接撑爆 token 预算。
 * 框架的做法是：把全文 offload 到外部存储，上下文里只留首尾预览 + {@code context_reload} 提示。</p>
 *
 * <p>关键不变量：</p>
 * <ol>
 *   <li>预览长度 = {@code min(1000, total/2)} —— 短结果不重复，长结果截一半；</li>
 *   <li>白名单工具（{@code read_file} / {@code grep} / {@code context_reload} 等）永不卸载 ——
 *       否则会形成「读 → 卸载 → 取回 → 再卸载」的死循环；</li>
 *   <li>offload 不可用时降级为截断提示，绝不丢内容语义。</li>
 * </ol>
 */
class ToolCallExecutorEvictionTest {

    /** 卸载阈值，测试中统一用这个值。 */
    private static final int EVICTION_THRESHOLD = 100;

    // ==================== 超阈值卸载 ====================

    @Test
    @DisplayName("结果超过阈值时 offload 全文，上下文只留首尾预览")
    void evict_largeResult_offloadedWithHeadAndTailPreview() {
        RecordingOffloadStore store = new RecordingOffloadStore();
        String raw = "A".repeat(5000);

        String result = execute(store, EVICTION_THRESHOLD, "custom_tool", raw, params());

        assertTrue(result.contains("[工具结果过大，已卸载]"),
                "应标记为已卸载，实际=" + result);
        assertTrue(result.contains("原文 5000 字符"), "应说明原文长度，实际=" + result);
        assertTrue(result.contains("uuid=uuid-1"), "应给出 offload uuid 以便 context_reload 取回");
        assertTrue(result.contains("context_reload"), "应提示如何取回完整内容");
        assertEquals(1, store.offloadCount(), "全文应被 offload 保存一次");
        assertEquals(raw, store.lastData(), "offload 的应是完整原文而非预览");
    }

    @Test
    @DisplayName("预览长度为 min(1000, total/2)")
    void evict_previewLength_isMinOf1000AndHalf() {
        // total = 5000 → preview = min(1000, 2500) = 1000
        String result = execute(new RecordingOffloadStore(), EVICTION_THRESHOLD,
                "custom_tool", "A".repeat(5000), params());

        assertTrue(result.contains("== 开头 1000 字符 =="),
                "长结果预览应为 1000 字符，实际=" + result);
        assertTrue(result.contains("== 结尾 1000 字符 =="));
        assertTrue(result.contains("中间 3000 字符省略"),
                "省略段长度应等于 total - 2*preview，实际=" + result);
    }

    @Test
    @DisplayName("较短的大结果预览取 total/2，不超过一半")
    void evict_shortLargeResult_previewIsHalf() {
        // total = 300 → preview = min(1000, 150) = 150
        String result = execute(new RecordingOffloadStore(), EVICTION_THRESHOLD,
                "custom_tool", "A".repeat(300), params());

        assertTrue(result.contains("== 开头 150 字符 =="),
                "短结果预览应为一半长度，实际=" + result);
        assertTrue(result.contains("中间 0 字符省略"),
                "总长 300 = 2*150 时中间段为空，实际=" + result);
    }

    @Test
    @DisplayName("预览内容确实是原文的开头与结尾，中间被省略")
    void evict_preview_containsHeadAndTailOfOriginal() {
        String head = "HEAD-MARKER";
        String tail = "TAIL-MARKER";
        String raw = head + "X".repeat(2000) + tail;
        // total = 2022 → preview = min(1000, 1011) = 1000，中间省略 2022 - 2000 = 22 字符
        int preview = Math.min(1000, raw.length() / 2);
        int omitted = raw.length() - 2 * preview;

        String result = execute(new RecordingOffloadStore(), EVICTION_THRESHOLD,
                "custom_tool", raw, params());

        assertTrue(result.contains(head), "预览应包含原文开头");
        assertTrue(result.contains(tail), "预览应包含原文结尾");
        assertTrue(result.contains("中间 " + omitted + " 字符省略"),
                "应标明省略的字符数，实际=" + result);
        assertTrue(result.contains("== 开头 " + preview + " 字符 =="),
                "预览长度应为 min(1000, total/2)，实际=" + result);
    }

    // ==================== 未超阈值 ====================

    @Test
    @DisplayName("结果未超阈值时原样返回，不卸载")
    void evict_belowThreshold_returnedAsIs() {
        RecordingOffloadStore store = new RecordingOffloadStore();
        String raw = "A".repeat(50);

        String result = execute(store, EVICTION_THRESHOLD, "custom_tool", raw, params());

        assertEquals(raw, result, "未超阈值的结果应原样返回");
        assertEquals(0, store.offloadCount(), "未超阈值时不应触发 offload");
    }

    @Test
    @DisplayName("结果长度正好等于阈值时不卸载（判定是「超过」而非「达到」）")
    void evict_exactlyAtThreshold_notEvicted() {
        RecordingOffloadStore store = new RecordingOffloadStore();
        String raw = "A".repeat(EVICTION_THRESHOLD);

        String result = execute(store, EVICTION_THRESHOLD, "custom_tool", raw, params());

        assertEquals(raw, result, "长度正好等于阈值时不应卸载");
        assertEquals(0, store.offloadCount());
    }

    @Test
    @DisplayName("阈值为 0（禁用卸载）时永不卸载")
    void evict_thresholdZero_disablesEviction() {
        RecordingOffloadStore store = new RecordingOffloadStore();
        String raw = "A".repeat(100_000);

        String result = execute(store, 0, "custom_tool", raw, params());

        assertEquals(raw, result, "阈值为 0 表示禁用卸载");
        assertEquals(0, store.offloadCount());
    }

    // ==================== 白名单工具 ====================

    @Test
    @DisplayName("白名单工具（read_file / grep / context_reload 等）超长也不卸载")
    void evict_whitelistedTools_neverEvicted() {
        for (String toolName : List.of("context_reload", "read_file", "write_file",
                "edit_file", "list_files", "glob_files", "grep", "TodoWrite")) {
            RecordingOffloadStore store = new RecordingOffloadStore();
            String raw = "A".repeat(5000);

            String result = execute(store, EVICTION_THRESHOLD, toolName, raw, params());

            assertEquals(raw, result,
                    toolName + " 属于卸载白名单，结果不应被改动");
            assertEquals(0, store.offloadCount(),
                    toolName + " 属于卸载白名单，不应触发 offload");
        }
    }

    @Test
    @DisplayName("白名单之外的工具仍会卸载（白名单不是全局豁免）")
    void evict_nonWhitelistedTool_stillEvicted() {
        RecordingOffloadStore store = new RecordingOffloadStore();

        String result = execute(store, EVICTION_THRESHOLD, "custom_tool",
                "A".repeat(5000), params());

        assertNotEquals("A".repeat(5000), result, "非白名单工具的超长结果应被卸载");
        assertEquals(1, store.offloadCount());
    }

    // ==================== offload 不可用时降级 ====================

    @Test
    @DisplayName("offloadStore 为 null 时降级为截断提示，语义不丢失")
    void evict_noOffloadStore_degradesToTruncation() {
        String result = execute(null, EVICTION_THRESHOLD, "custom_tool",
                "A".repeat(5000), params());

        assertTrue(result.contains("[工具结果过大，已截断]"),
                "无存储时应标记为截断而非卸载，实际=" + result);
        assertTrue(result.contains("offload 不可用，全文未保留"),
                "应明确告知原文未保留，避免 Agent 误以为可取回");
        assertFalse(result.contains("uuid="), "无存储时不应出现 uuid 引用");
    }

    @Test
    @DisplayName("无 conversationId 时不 offload，降级为截断")
    void evict_noConversationId_degradesToTruncation() {
        RecordingOffloadStore store = new RecordingOffloadStore();
        RunnableParams params = RunnableParams.builder().userId("u-1").build();

        String result = execute(store, EVICTION_THRESHOLD, "custom_tool",
                "A".repeat(5000), params);

        assertTrue(result.contains("[工具结果过大，已截断]"),
                "缺 conversationId 时无法定位存储，应降级为截断");
        assertEquals(0, store.offloadCount(), "无 conversationId 时不应 offload");
    }

    // ==================== 辅助 ====================

    private RunnableParams params() {
        return RunnableParams.builder()
                .conversationId("conv-1")
                .userId("u-1")
                .build();
    }

    /**
     * 通过真实的 {@code executeSingleTool} 路径触发卸载 ——
     * 该方法是卸载逻辑的唯一入口，绕开它测不到真实行为。
     */
    private String execute(OffloadStore store, int evictionChars, String toolName,
                           String rawResult, RunnableParams params) {
        ToolCallback callback = stubTool(toolName, rawResult);
        ToolCallExecutor executor = new ToolCallExecutor(
                Map.of(toolName, callback), new ObjectMapper(), "ask_user",
                HookManager.EMPTY, store, evictionChars);

        ToolCallExecutor.ToolExecutionResult result = executor.executeSingleTool(
                new AssistantMessage.ToolCall("tc-1", "function", toolName, "{}"), params);

        return result.rawResult();
    }

    /**
     * 返回固定文本的工具桩。
     */
    private ToolCallback stubTool(String name, String result) {
        return new ToolCallback() {
            @Override
            public ToolDefinition getToolDefinition() {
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

            @Override
            public String call(String toolInput) {
                return result;
            }
        };
    }

    /**
     * 记录型 {@link OffloadStore}：记录 offload 的原文内容。
     */
    private static class RecordingOffloadStore implements OffloadStore {

        private final Map<String, List<Message>> store = new LinkedHashMap<>();
        private int counter = 0;

        @Override
        public String offload(String conversationId, long sessionId, String userId, List<Message> messages) {
            String uuid = "uuid-" + (++counter);
            store.put(uuid, List.copyOf(messages));
            return uuid;
        }

        @Override
        public List<Message> load(String conversationId, String uuid) {
            return store.getOrDefault(uuid, List.of());
        }

        int offloadCount() {
            return store.size();
        }

        /** 最近一次 offload 的原始响应数据。 */
        String lastData() {
            List<Message> last = new ArrayList<>(store.values()).get(store.size() - 1);
            return ((ToolResponseMessage) last.get(0))
                    .getResponses().get(0).responseData();
        }
    }
}
