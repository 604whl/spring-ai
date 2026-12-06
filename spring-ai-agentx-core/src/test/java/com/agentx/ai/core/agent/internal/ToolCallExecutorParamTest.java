package com.agentx.ai.core.agent.internal;

import com.agentx.ai.core.hook.HookManager;
import com.agentx.ai.core.model.RunnableParams;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link ToolCallExecutor} 的工具入参处理单元测试。
 *
 * <p>覆盖两个关键防线：</p>
 * <ol>
 *   <li>{@code sanitizeToolCalls} —— LLM 返回的 arguments 不是合法 JSON 时替换为 {@code {}}，
 *       避免下一轮 API 调用 400；</li>
 *   <li>{@code replaceToolParams} —— 框架参数（userId 等）按工具 inputSchema 白名单注入，
 *       防止污染 MCP 服务端的严格参数校验。</li>
 * </ol>
 */
class ToolCallExecutorParamTest {

    private final ToolCallExecutor executor = new ToolCallExecutor(
            Map.of(), new ObjectMapper(), "ask_user", HookManager.EMPTY, null, 0);

    // ==================== sanitizeToolCalls ====================

    @Test
    @DisplayName("全部参数合法时，原样返回不改动")
    void sanitizeToolCalls_allValid_returnsUnchanged() {
        List<AssistantMessage.ToolCall> calls = List.of(
                new AssistantMessage.ToolCall("id-1", "function", "search_kb", "{\"query\":\"AI\"}"),
                new AssistantMessage.ToolCall("id-2", "function", "analyze", "{\"text\":\"hello\"}"));

        List<AssistantMessage.ToolCall> result = executor.sanitizeToolCalls(calls);

        assertEquals(2, result.size());
        assertEquals("{\"query\":\"AI\"}", result.get(0).arguments());
        assertEquals("{\"text\":\"hello\"}", result.get(1).arguments());
    }

    @Test
    @DisplayName("arguments 不是合法 JSON 时被替换为空对象")
    void sanitizeToolCalls_invalidJson_replacedWithEmptyObject() {
        List<AssistantMessage.ToolCall> calls = List.of(
                new AssistantMessage.ToolCall("id-1", "function", "search_kb", "{not-json"));

        List<AssistantMessage.ToolCall> result = executor.sanitizeToolCalls(calls);

        assertEquals(1, result.size());
        assertEquals("{}", result.get(0).arguments(),
                "非法 JSON 的 arguments 应被替换为空对象，避免下游 400");
    }

    @Test
    @DisplayName("仅部分调用非法时，合法项保持原样，非法项被修复")
    void sanitizeToolCalls_partialInvalid_fixesOnlyInvalid() {
        List<AssistantMessage.ToolCall> calls = List.of(
                new AssistantMessage.ToolCall("id-1", "function", "ok_tool", "{\"a\":1}"),
                new AssistantMessage.ToolCall("id-2", "function", "bad_tool", "{{{"),
                new AssistantMessage.ToolCall("id-3", "function", "ok_tool2", "{\"b\":2}"));

        List<AssistantMessage.ToolCall> result = executor.sanitizeToolCalls(calls);

        assertEquals("{\"a\":1}", result.get(0).arguments());
        assertEquals("{}", result.get(1).arguments());
        assertEquals("{\"b\":2}", result.get(2).arguments());
    }

    @Test
    @DisplayName("arguments 为 null 或空白时按合法处理，不做替换")
    void sanitizeToolCalls_nullOrBlank_keptAsIs() {
        List<AssistantMessage.ToolCall> calls = List.of(
                new AssistantMessage.ToolCall("id-1", "function", "t1", null),
                new AssistantMessage.ToolCall("id-2", "function", "t2", "   "));

        List<AssistantMessage.ToolCall> result = executor.sanitizeToolCalls(calls);

        assertEquals(2, result.size());
        assertEquals(null, result.get(0).arguments());
        assertEquals("   ", result.get(1).arguments());
    }

    @Test
    @DisplayName("空列表返回空列表，不抛异常")
    void sanitizeToolCalls_emptyList() {
        assertTrue(executor.sanitizeToolCalls(List.of()).isEmpty());
    }

    // ==================== replaceToolParams ====================

    @Test
    @DisplayName("toolParams 为空时 args 原样返回")
    void replaceToolParams_emptyParams_returnsOriginal() {
        ToolCallback cb = tool("search_kb", "{\"properties\":{\"query\":{}}}");
        String args = "{\"query\":\"AI\"}";

        String result = invokeReplace(cb, args, Map.of("userId", "u-1"));

        assertEquals(args, result, "无 toolParams 时不应改动模型产出的参数");
    }

    @Test
    @DisplayName("LLM 漏填 userId 时被增量补上")
    void replaceToolParams_missingField_isInjected() {
        ToolCallback cb = tool("search_kb",
                "{\"type\":\"object\",\"properties\":{\"query\":{},\"userId\":{}}}");

        String result = invokeReplace(cb, "{\"query\":\"AI\"}", Map.of("userId", "u-42"));

        assertTrue(result.contains("\"userId\":\"u-42\""),
                "LLM 漏掉的框架参数应被补上，实际结果：" + result);
        assertTrue(result.contains("\"query\":\"AI\""), "原有业务参数应保留");
    }

    @Test
    @DisplayName("LLM 乱填或填占位值时覆盖为框架真值")
    void replaceToolParams_fakeValue_isOverwritten() {
        ToolCallback cb = tool("search_kb",
                "{\"type\":\"object\",\"properties\":{\"query\":{},\"userId\":{}}}");

        String result = invokeReplace(cb,
                "{\"query\":\"AI\",\"userId\":\"hallucinated\"}", Map.of("userId", "u-42"));

        assertTrue(result.contains("\"userId\":\"u-42\""),
                "框架参数不应相信 LLM，应覆盖为真值，实际结果：" + result);
        assertFalse(result.contains("hallucinated"),
                "LLM 编造的 userId 应被移除，实际结果：" + result);
    }

    @Test
    @DisplayName("工具 inputSchema 未声明的字段被跳过，不污染 MCP 严格校验")
    void replaceToolParams_undeclaredField_isSkipped() {
        // 工具只声明了 query，未声明 userId —— 注入会导致 MCP 服务端报 unexpected_keyword_argument
        ToolCallback cb = tool("search_kb", "{\"type\":\"object\",\"properties\":{\"query\":{}}}");

        String result = invokeReplace(cb, "{\"query\":\"AI\"}", Map.of("userId", "u-42"));

        assertFalse(result.contains("userId"),
                "工具未声明的字段不应注入，实际结果：" + result);
        assertTrue(result.contains("\"query\":\"AI\""), "已声明字段的原有值应保留");
    }

    @Test
    @DisplayName("拿不到 schema 时保守跳过注入，不污染参数")
    void replaceToolParams_noSchema_skipsInjection() {
        ToolCallback cb = tool("search_kb", null);

        String args = "{\"query\":\"AI\"}";
        String result = invokeReplace(cb, args, Map.of("userId", "u-42"));

        assertEquals(args, result, "无法解析 schema 时应原样返回");
    }

    @Test
    @DisplayName("argsJson 不是合法 JSON 时原样返回，不做注入")
    void replaceToolParams_invalidArgs_returnsOriginal() {
        ToolCallback cb = tool("search_kb",
                "{\"type\":\"object\",\"properties\":{\"query\":{},\"userId\":{}}}");

        String args = "{broken";
        String result = invokeReplace(cb, args, Map.of("userId", "u-42"));

        assertEquals(args, result, "参数非法 JSON 时应原样返回，交由 sanitizeToolCalls 处理");
    }

    @Test
    @DisplayName("注入支持非字符串类型（Number / Boolean）")
    void replaceToolParams_nonStringType_supported() {
        ToolCallback cb = tool("stat_tool",
                "{\"type\":\"object\",\"properties\":{\"page\":{},\"flag\":{}}}");

        String result = invokeReplace(cb, "{}", Map.of("page", 3, "flag", true));

        assertTrue(result.contains("\"page\":3"), "Number 类型应正确注入，实际结果：" + result);
        assertTrue(result.contains("\"flag\":true"), "Boolean 类型应正确注入，实际结果：" + result);
    }

    // ==================== 辅助 ====================

    /**
     * 通过反射调用私有的 replaceToolParams —— 该方法是框架的入参防线，
     * 无公开入口，直接验证其行为最贴近真实调用路径。
     */
    private String invokeReplace(ToolCallback callback, String argsJson, Map<String, Object> toolParams) {
        try {
            RunnableParams params = RunnableParams.builder()
                    .addToolParams(toolParams)
                    .build();
            var method = ToolCallExecutor.class.getDeclaredMethod(
                    "replaceToolParams", ToolCallback.class, String.class, RunnableParams.class);
            method.setAccessible(true);
            return (String) method.invoke(executor, callback, argsJson, params);
        } catch (Exception e) {
            throw new AssertionError("反射调用 replaceToolParams 失败", e);
        }
    }

    /**
     * 构造一个带指定 inputSchema 的工具桩。
     */
    private ToolCallback tool(String name, String inputSchema) {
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
                        return inputSchema;
                    }
                };
            }

            @Override
            public String call(String toolInput) {
                return "{}";
            }
        };
    }
}
