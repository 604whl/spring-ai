package com.agentx.ai.core.agent.internal;

import com.agentx.ai.core.hook.HookManager;
import com.agentx.ai.core.model.PendingToolCall;
import com.agentx.ai.core.model.RunnableParams;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;

import java.util.LinkedHashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link ToolCallExecutor#resolveResumeToolResult} 的 HITL 审批语义单元测试。
 *
 * <p>HITL（Human-in-the-Loop）的核心决策点是<b>「用户的这次回复到底意味着批准还是拒绝」</b>。
 * 判断错了有两种后果：</p>
 * <ul>
 *   <li>把「拒绝」误判为「批准」→ 未经用户同意就执行了有副作用的工具（删数据、发消息、花钱）；</li>
 *   <li>把「批准」误判为「拒绝」→ 工具永远不执行，Agent 卡死在等待状态。</li>
 * </ul>
 *
 * <p>框架的判定规则是<b>白名单精确匹配</b>：只有命中 {@code APPROVAL_KEYWORDS}
 * 的回复才算批准，其余一律视为拒绝 —— 这是「默认安全」的选择，
 * 因为把不确定的回复当批准的风险远大于当成拒绝。</p>
 */
class ToolCallExecutorApprovalTest {

    private static final String ASK_USER_TOOL = "ask_user";

    /** 记录是否被真正执行的工具桩。 */
    private static class RecordingTool implements ToolCallback {
        private int callCount = 0;

        @Override
        public ToolDefinition getToolDefinition() {
            return new ToolDefinition() {
                @Override
                public String name() {
                    return "dangerous_tool";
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
            callCount++;
            return "工具已执行";
        }
    }

    private RecordingTool tool;

    private ToolCallExecutor executor() {
        tool = new RecordingTool();
        Map<String, ToolCallback> tools = new LinkedHashMap<>();
        tools.put("dangerous_tool", tool);
        return new ToolCallExecutor(tools, new ObjectMapper(), ASK_USER_TOOL,
                HookManager.EMPTY, null, 0);
    }

    private PendingToolCall ptc(String id, String name) {
        return new PendingToolCall(id, name, "{}");
    }

    private AssistantMessage.ToolCall toolCall(String id, String name) {
        return new AssistantMessage.ToolCall(id, "function", name, "{}");
    }

    private RunnableParams params() {
        return RunnableParams.builder().conversationId("conv-1").userId("u-1").build();
    }

    // ==================== 批准语义 ====================

    @Test
    @DisplayName("英文关键词 ok 视为批准，工具被真实执行")
    void approval_keywordOk_executesTool() {
        ToolCallExecutor executor = executor();

        String result = executor.resolveResumeToolResult(
                ptc("tc-1", "dangerous_tool"), toolCall("tc-1", "dangerous_tool"),
                Map.of("tc-1", "ok"), params());

        assertEquals("工具已执行", result, "批准后应返回工具的真实执行结果");
        assertEquals(1, tool.callCount, "批准后工具必须被真正执行一次");
    }

    @Test
    @DisplayName("英文关键词 yes / y / approve / confirm 均视为批准")
    void approval_englishKeywords_executeTool() {
        for (String keyword : new String[]{"yes", "y", "approve", "confirm", "OK", "Yes", "YES"}) {
            ToolCallExecutor executor = executor();

            String result = executor.resolveResumeToolResult(
                    ptc("tc-1", "dangerous_tool"), toolCall("tc-1", "dangerous_tool"),
                    Map.of("tc-1", keyword), params());

            assertEquals("工具已执行", result,
                    "关键词 '" + keyword + "' 应被识别为批准");
            assertEquals(1, tool.callCount,
                    "关键词 '" + keyword + "' 应触发一次真实执行");
        }
    }

    @Test
    @DisplayName("中文关键词（好 / 好的 / 确认 / 同意 / 是 / 是的）均视为批准")
    void approval_chineseKeywords_executeTool() {
        for (String keyword : new String[]{"好", "好的", "确认", "同意", "是", "是的"}) {
            ToolCallExecutor executor = executor();

            String result = executor.resolveResumeToolResult(
                    ptc("tc-1", "dangerous_tool"), toolCall("tc-1", "dangerous_tool"),
                    Map.of("tc-1", keyword), params());

            assertEquals("工具已执行", result,
                    "关键词 '" + keyword + "' 应被识别为批准");
            assertEquals(1, tool.callCount,
                    "关键词 '" + keyword + "' 应触发一次真实执行");
        }
    }

    @Test
    @DisplayName("关键词前后有空白时被 trim 后仍视为批准")
    void approval_surroundingWhitespace_stillApproved() {
        ToolCallExecutor executor = executor();

        String result = executor.resolveResumeToolResult(
                ptc("tc-1", "dangerous_tool"), toolCall("tc-1", "dangerous_tool"),
                Map.of("tc-1", "  ok  "), params());

        assertEquals("工具已执行", result, "空白应被忽略后再匹配关键词");
        assertEquals(1, tool.callCount);
    }

    // ==================== 拒绝语义 ====================

    @Test
    @DisplayName("非关键词回复视为拒绝，工具不执行")
    void approval_nonKeyword_isRejected() {
        ToolCallExecutor executor = executor();

        String result = executor.resolveResumeToolResult(
                ptc("tc-1", "dangerous_tool"), toolCall("tc-1", "dangerous_tool"),
                Map.of("tc-1", "不要执行"), params());

        assertTrue(result.contains("被用户拒绝执行"),
                "非关键词应视为拒绝，实际=" + result);
        assertEquals(0, tool.callCount, "拒绝时工具绝不能被执行");
    }

    @Test
    @DisplayName("明确说「no」视为拒绝")
    void approval_explicitNo_isRejected() {
        ToolCallExecutor executor = executor();

        String result = executor.resolveResumeToolResult(
                ptc("tc-1", "dangerous_tool"), toolCall("tc-1", "dangerous_tool"),
                Map.of("tc-1", "no"), params());

        assertTrue(result.contains("被用户拒绝执行"), "no 应视为拒绝，实际=" + result);
        assertEquals(0, tool.callCount);
    }

    @Test
    @DisplayName("空回复视为拒绝（默认安全）")
    void approval_emptyResponse_isRejected() {
        ToolCallExecutor executor = executor();

        String result = executor.resolveResumeToolResult(
                ptc("tc-1", "dangerous_tool"), toolCall("tc-1", "dangerous_tool"),
                Map.of("tc-1", ""), params());

        assertTrue(result.contains("被用户拒绝执行"), "空回复应视为拒绝，实际=" + result);
        assertEquals(0, tool.callCount);
    }

    @Test
    @DisplayName("回复缺失（toolResults 中无该 id）视为拒绝")
    void approval_missingResponse_isRejected() {
        ToolCallExecutor executor = executor();

        String result = executor.resolveResumeToolResult(
                ptc("tc-1", "dangerous_tool"), toolCall("tc-1", "dangerous_tool"),
                Map.of(), params());

        assertTrue(result.contains("被用户拒绝执行"), "缺失回复应视为拒绝，实际=" + result);
        assertEquals(0, tool.callCount);
    }

    @Test
    @DisplayName("回复为 null 时视为拒绝，不抛 NPE")
    void approval_nullResponse_isRejected() {
        ToolCallExecutor executor = executor();

        Map<String, String> responses = new LinkedHashMap<>();
        responses.put("tc-1", null);

        String result = executor.resolveResumeToolResult(
                ptc("tc-1", "dangerous_tool"), toolCall("tc-1", "dangerous_tool"),
                responses, params());

        assertTrue(result.contains("被用户拒绝执行"), "null 回复应视为拒绝，实际=" + result);
        assertEquals(0, tool.callCount);
    }

    @Test
    @DisplayName("包含关键词但不是精确匹配（如「好的，我再想想」）视为拒绝")
    void approval_containsKeywordButNotExact_isRejected() {
        ToolCallExecutor executor = executor();

        String result = executor.resolveResumeToolResult(
                ptc("tc-1", "dangerous_tool"), toolCall("tc-1", "dangerous_tool"),
                Map.of("tc-1", "好的，我再想想"), params());

        assertTrue(result.contains("被用户拒绝执行"),
                "白名单是精确匹配，包含关键词不等于批准，实际=" + result);
        assertEquals(0, tool.callCount);
    }

    @Test
    @DisplayName("拒绝时结果中保留用户的原始回复，便于 LLM 理解用户意图")
    void approval_rejected_containsOriginalResponse() {
        ToolCallExecutor executor = executor();

        String result = executor.resolveResumeToolResult(
                ptc("tc-1", "dangerous_tool"), toolCall("tc-1", "dangerous_tool"),
                Map.of("tc-1", "这个操作有风险"), params());

        assertTrue(result.contains("这个操作有风险"),
                "拒绝结果应带上用户原话供 LLM 参考，实际=" + result);
    }

    // ==================== ask_user 工具 ====================

    @Test
    @DisplayName("ask_user 工具：用户回答即结果，工具不执行")
    void askUser_userAnswerIsResult_toolNotExecuted() {
        ToolCallExecutor executor = executor();

        String result = executor.resolveResumeToolResult(
                ptc("tc-1", ASK_USER_TOOL), toolCall("tc-1", ASK_USER_TOOL),
                Map.of("tc-1", "用户提供的答案"), params());

        assertEquals("用户提供的答案", result, "ask_user 的回答应原样作为工具结果");
        assertEquals(0, tool.callCount, "ask_user 不应触发任何工具执行");
    }

    @Test
    @DisplayName("ask_user 工具：即使回答是「ok」也不走执行分支")
    void askUser_approvalKeyword_stillJustReturnsAnswer() {
        ToolCallExecutor executor = executor();

        String result = executor.resolveResumeToolResult(
                ptc("tc-1", ASK_USER_TOOL), toolCall("tc-1", ASK_USER_TOOL),
                Map.of("tc-1", "ok"), params());

        assertEquals("ok", result, "ask_user 分支优先于审批分支");
        assertFalse(result.contains("被用户拒绝执行"), "ask_user 分支不应走拒绝逻辑");
    }

    @Test
    @DisplayName("ask_user 工具：回答缺失时返回空串，不抛异常")
    void askUser_missingAnswer_returnsEmpty() {
        ToolCallExecutor executor = executor();

        String result = executor.resolveResumeToolResult(
                ptc("tc-1", ASK_USER_TOOL), toolCall("tc-1", ASK_USER_TOOL),
                Map.of(), params());

        assertEquals("", result, "回答缺失时返回空串");
    }

    // ==================== 未知工具 ====================

    @Test
    @DisplayName("已批准但工具不在注册表中：原样返回用户回复")
    void unknownTool_approved_returnsUserResponse() {
        ToolCallExecutor executor = executor();

        String result = executor.resolveResumeToolResult(
                ptc("tc-1", "not_registered"), toolCall("tc-1", "not_registered"),
                Map.of("tc-1", "ok"), params());

        assertEquals("ok", result, "未注册工具无法执行，应回退为用户回复");
    }
}
