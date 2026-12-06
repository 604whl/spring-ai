package com.agentx.ai.core.agent.internal;

import com.agentx.ai.core.hook.HookManager;
import com.agentx.ai.core.model.RunnableParams;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link ToolCallExecutor#closeDanglingToolCalls} 单元测试。
 *
 * <p><b>为什么这个方法重要</b>：OpenAI / Anthropic 等所有主流 LLM API 都要求
 * 「每个 {@code tool_call} 必须跟一个同 id 的 {@code tool} 响应」，否则下一轮请求直接返回 400。
 * 当 Agent 被中断或被 HITL 拦截时，链尾往往存在「已发起但未执行」的工具调用 ——
 * 这时若不补占位响应，落库的消息链就是非法的，恢复时会直接报错。</p>
 *
 * <p>关键不变量：</p>
 * <ol>
 *   <li>只为<b>确实没有响应</b>的 tool_call 补占位，已响应的绝不能补（否则出现重复响应）；</li>
 *   <li>链尾不是 {@code assistant(tool_calls)} 时不动作（说明没有待闭合的调用）；</li>
 *   <li>占位响应必须带上原工具名与参数，让 LLM 知道「这个工具被中断了」。</li>
 * </ol>
 */
class ToolCallExecutorDanglingTest {

    private final ToolCallExecutor executor = new ToolCallExecutor(
            Map.of(), new ObjectMapper(), "ask_user", HookManager.EMPTY, null, 0);

    // ==================== 需要补占位 ====================

    @Test
    @DisplayName("链尾 assistant(tool_calls) 缺失响应时补占位 ToolResponse")
    void closeDangling_missingResponse_addsPlaceholder() {
        List<Message> messages = new ArrayList<>();
        messages.add(new UserMessage("请求"));
        messages.add(AssistantMessage.builder()
                .content("")
                .toolCalls(List.of(
                        new AssistantMessage.ToolCall("tc-1", "function", "search", "{\"q\":\"AI\"}")))
                .build());

        executor.closeDanglingToolCalls(messages, null);

        assertEquals(3, messages.size(), "应补 1 条占位响应，实际=" + messages.size());
        ToolResponseMessage placeholder = assertInstanceOf(
                ToolResponseMessage.class, messages.get(2), "占位应是 ToolResponseMessage");
        assertEquals("tc-1", placeholder.getResponses().get(0).id(),
                "占位响应的 id 必须与 tool_call 对应");
        assertEquals("search", placeholder.getResponses().get(0).name(), "占位响应应带工具名");
        assertTrue(placeholder.getResponses().get(0).responseData().contains("search"),
                "占位内容应说明是哪个工具被中断，实际=" + placeholder.getResponses().get(0).responseData());
        assertTrue(placeholder.getResponses().get(0).responseData().contains("{\"q\":\"AI\"}"),
                "占位内容应带上原参数，实际=" + placeholder.getResponses().get(0).responseData());
    }

    @Test
    @DisplayName("一次 tool_call 多个时，缺失的补、已响应的保留")
    void closeDangling_partialResponse_fillsOnlyMissing() {
        List<Message> messages = new ArrayList<>();
        messages.add(AssistantMessage.builder()
                .content("")
                .toolCalls(List.of(
                        new AssistantMessage.ToolCall("tc-1", "function", "a", "{}"),
                        new AssistantMessage.ToolCall("tc-2", "function", "b", "{}"),
                        new AssistantMessage.ToolCall("tc-3", "function", "c", "{}")))
                .build());
        // tc-1 已响应（中断瞬间恰好执行完成），tc-2 / tc-3 未响应
        messages.add(ToolResponseMessage.builder()
                .responses(List.of(new ToolResponseMessage.ToolResponse("tc-1", "a", "已完成")))
                .build());

        executor.closeDanglingToolCalls(messages, null);

        assertEquals(4, messages.size(),
                "应只为 tc-2、tc-3 补 2 条占位，实际=" + messages.size());

        List<String> ids = new ArrayList<>();
        for (int i = 1; i < messages.size(); i++) {
            ToolResponseMessage trm = assertInstanceOf(ToolResponseMessage.class, messages.get(i));
            ids.add(trm.getResponses().get(0).id());
        }
        assertEquals(List.of("tc-1", "tc-2", "tc-3"), ids,
                "tc-1 的真实响应应保留在前，tc-2/tc-3 补占位在后，实际=" + ids);
    }

    @Test
    @DisplayName("链尾是 assistant(tool_calls) 后直接跟若干 tool 响应时仍能定位到待闭合的调用")
    void closeDangling_skipsTrailingToolResponses() {
        List<Message> messages = new ArrayList<>();
        messages.add(AssistantMessage.builder()
                .content("")
                .toolCalls(List.of(
                        new AssistantMessage.ToolCall("tc-1", "function", "a", "{}"),
                        new AssistantMessage.ToolCall("tc-2", "function", "b", "{}")))
                .build());
        messages.add(ToolResponseMessage.builder()
                .responses(List.of(new ToolResponseMessage.ToolResponse("tc-1", "a", "结果")))
                .build());

        executor.closeDanglingToolCalls(messages, null);

        assertEquals(3, messages.size(), "应只为 tc-2 补 1 条占位");
        ToolResponseMessage placeholder = assertInstanceOf(ToolResponseMessage.class, messages.get(2));
        assertEquals("tc-2", placeholder.getResponses().get(0).id());
    }

    // ==================== 不应动作 ====================

    @Test
    @DisplayName("所有 tool_call 都已响应时不补任何占位")
    void closeDangling_allResponded_addsNothing() {
        List<Message> messages = new ArrayList<>();
        messages.add(AssistantMessage.builder()
                .content("")
                .toolCalls(List.of(
                        new AssistantMessage.ToolCall("tc-1", "function", "a", "{}"),
                        new AssistantMessage.ToolCall("tc-2", "function", "b", "{}")))
                .build());
        messages.add(ToolResponseMessage.builder()
                .responses(List.of(new ToolResponseMessage.ToolResponse("tc-1", "a", "结果")))
                .build());
        messages.add(ToolResponseMessage.builder()
                .responses(List.of(new ToolResponseMessage.ToolResponse("tc-2", "b", "结果")))
                .build());

        executor.closeDanglingToolCalls(messages, null);

        assertEquals(3, messages.size(), "全部已响应时不应补占位，实际=" + messages.size());
    }

    @Test
    @DisplayName("链尾是纯文本 assistant（无 tool_calls）时不动作")
    void closeDangling_tailIsPlainAssistant_doesNothing() {
        List<Message> messages = new ArrayList<>();
        messages.add(new UserMessage("请求"));
        messages.add(new AssistantMessage("最终回复"));

        executor.closeDanglingToolCalls(messages, null);

        assertEquals(2, messages.size(), "链尾无待闭合调用时不应补占位");
    }

    @Test
    @DisplayName("链尾是 user 消息时不动作")
    void closeDangling_tailIsUser_doesNothing() {
        List<Message> messages = new ArrayList<>();
        messages.add(new AssistantMessage("最终回复"));
        messages.add(new UserMessage("下一轮请求"));

        executor.closeDanglingToolCalls(messages, null);

        assertEquals(2, messages.size());
    }

    @Test
    @DisplayName("空消息列表时不抛异常")
    void closeDangling_emptyList_isSafe() {
        List<Message> messages = new ArrayList<>();

        executor.closeDanglingToolCalls(messages, null);

        assertTrue(messages.isEmpty());
    }

    @Test
    @DisplayName("只有 tool 响应、没有 assistant(tool_calls) 时不动作")
    void closeDangling_onlyToolResponses_doesNothing() {
        List<Message> messages = new ArrayList<>();
        messages.add(ToolResponseMessage.builder()
                .responses(List.of(new ToolResponseMessage.ToolResponse("tc-1", "a", "结果")))
                .build());

        executor.closeDanglingToolCalls(messages, null);

        assertEquals(1, messages.size(), "没有对应的 assistant(tool_calls) 时不应补占位");
    }

    @Test
    @DisplayName("中间的 assistant(tool_calls) 不受影响，只闭合链尾那一个")
    void closeDangling_onlyClosesTailAssistant() {
        List<Message> messages = new ArrayList<>();
        // 中间的 assistant(tool_calls) —— 其响应已存在
        messages.add(AssistantMessage.builder()
                .content("")
                .toolCalls(List.of(new AssistantMessage.ToolCall("tc-1", "function", "a", "{}")))
                .build());
        messages.add(ToolResponseMessage.builder()
                .responses(List.of(new ToolResponseMessage.ToolResponse("tc-1", "a", "结果")))
                .build());
        // 链尾的 assistant(tool_calls) —— 缺响应
        messages.add(AssistantMessage.builder()
                .content("")
                .toolCalls(List.of(new AssistantMessage.ToolCall("tc-2", "function", "b", "{}")))
                .build());

        executor.closeDanglingToolCalls(messages, null);

        assertEquals(4, messages.size(), "只应闭合链尾那一个");
        ToolResponseMessage placeholder = assertInstanceOf(ToolResponseMessage.class, messages.get(3));
        assertEquals("tc-2", placeholder.getResponses().get(0).id());
    }

    // ==================== 辅助 ====================

    /**
     * 供 {@link ToolCallExecutorParamTest} 复用的工具桩工厂（保持本测试类自包含）。
     */
    static ToolCallback stubTool(String name, String result) {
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

    private RunnableParams params() {
        return RunnableParams.builder().conversationId("conv-1").userId("u-1").build();
    }
}
