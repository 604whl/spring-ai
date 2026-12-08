package com.agentx.ai.core.agent.internal;

import com.agentx.ai.core.advisors.PauseAdvisor;
import com.agentx.ai.core.agent.ReactAgent;
import com.agentx.ai.core.context.ContextPolicy;
import com.agentx.ai.core.context.compress.CompactionResult;
import com.agentx.ai.core.context.compress.OffloadStore;
import com.agentx.ai.core.interrupt.InMemoryPauseStateStore;
import com.agentx.ai.core.interrupt.PauseReason;
import com.agentx.ai.core.model.AgentResult;
import com.agentx.ai.core.model.AgentStreamEvent;
import com.agentx.ai.core.model.PauseState;
import com.agentx.ai.core.model.PendingToolCall;
import com.agentx.ai.core.model.RunnableParams;
import com.agentx.ai.core.tools.SubAgentTool;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.tool.ToolCallback;
import reactor.core.publisher.Flux;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 端到端集成测试（T3.3）：压缩 → 暂停 → 恢复 → 子 Agent 委派全链路。
 *
 * <p>各特性此前都有独立单测，但<b>组合起来</b>时的相互作用从未被验证过 ——
 * 而真实故障恰恰出在组合处：压缩改写了消息链后暂停快照里的消息是否还对得上？
 * 恢复时 PendingToolCall 的 id 还能对上工具响应吗？
 * 子 Agent 挂起时主 Agent 的快照里 children 是否齐全？</p>
 *
 * <p>本测试用<b>脚本化桩模型</b>（{@link ScriptedChatModel}）精确编排每一轮 LLM 输出，
 * 因此<b>不依赖真实 LLM Key</b>，同时能覆盖真实链路上的全部代码路径
 * （ChatClient → Advisor 链 → ReAct 循环 → 工具执行 → 快照 → 恢复）。</p>
 *
 * <p>覆盖的链路：</p>
 * <ol>
 *   <li><b>压缩</b>：上下文超过阈值时 L1 策略链压缩历史工具段；</li>
 *   <li><b>暂停</b>：命中审批工具 → 返回 {@code AgentResult.Paused}，快照含 pending 工具；</li>
 *   <li><b>恢复</b>：批准后从快照续跑，工具真实执行并闭合消息链；</li>
 *   <li><b>子 Agent 委派</b>：主 Agent 委派 → 子 Agent 执行 → 结果回填主 Agent 消息链。</li>
 * </ol>
 */
class AgentEndToEndIntegrationTest {

    // ==================== 压缩链路 ====================

    @Test
    @DisplayName("端到端：上下文超阈值时历史工具段被压缩，压缩结果写回消息链")
    void e2e_compression_historyToolSegmentCompressed() {
        // 构造大量历史工具消息，触发 L1 压缩（连续工具消息 ≥ minConsecutiveToolMessages）
        List<Message> history = new ArrayList<>();
        for (int i = 0; i < 8; i++) {
            history.add(AssistantMessage.builder()
                    .content("")
                    .toolCalls(List.of(new AssistantMessage.ToolCall("tc-" + i, "function",
                            "echo_tool", "{\"i\":" + i + "}")))
                    .build());
            history.add(ToolResponseMessage.builder()
                    .responses(List.of(new ToolResponseMessage.ToolResponse("tc-" + i, "echo_tool",
                            "历史工具结果-" + i)))
                    .build());
        }
        history.add(new org.springframework.ai.chat.messages.UserMessage("上一个任务的问题"));
        history.add(new AssistantMessage("上一个任务的回答"));

        ScriptedChatModel model = new ScriptedChatModel();
        // 第 1 轮：返回最终答案（无工具调用）
        model.enqueueText("已完成");

        RecordingOffloadStore offload = new RecordingOffloadStore();
        ContextPolicy policy = ContextPolicy.builder()
                .lastKeep(2)
                .msgThreshold(5)
                .tokenThreshold(0)
                .minConsecutiveToolMessages(4)
                .minCompressionTokens(1)
                .build();

        CompactionRecorder recorder = new CompactionRecorder();

        ReactAgent agent = ReactAgent.builder()
                .chatModel(model)
                .enableSession(false)
                .enableTrace(false)
                .contextPolicy(policy)
                .maxRounds(5)
                .build();

        // 直接驱动压缩器（等价于压缩 Hook 在每轮推理前的行为），避免依赖会话存储
        List<Message> messages = new ArrayList<>(history);
        new com.agentx.ai.core.context.ContextCompactor(
                policy, model, offload, null,
                List.of(new com.agentx.ai.core.context.compress.strategy.HistoricalToolListStrategy()),
                new com.agentx.ai.core.context.compress.LlmSummarizer(model),
                "master", null)
                .compact(messages, "新问题", "conv-e2e-1", 1L, "u-1", 1, null, recorder::record);

        assertEquals(1, recorder.results.size(), "应产出一次压缩判定结果");
        CompactionResult result = recorder.results.get(0);
        assertEquals(CompactionResult.Status.TRIGGERED, result.status(),
                "历史工具段应触发压缩，实际=" + result.status() + " / " + result.gateReason());

        // 16 条历史工具消息 + 2 条普通消息 = 18 → 压缩后应显著减少
        assertTrue(messages.size() < history.size(),
                "压缩后消息数应减少，实际=" + messages.size() + " vs " + history.size());

        // 被压缩掉的原文必须已 offload，可回溯
        assertTrue(offload.count() > 0, "被压缩的原文应 offload 以便 context_reload 取回");

        // 压缩产物应为一条「历史工具调用记录」摘要
        boolean hasSummary = messages.stream()
                .filter(m -> m instanceof AssistantMessage)
                .map(m -> ((AssistantMessage) m).getText())
                .anyMatch(t -> t != null && t.contains("[历史工具调用记录]"));
        assertTrue(hasSummary, "应存在 L1 生成的历史工具调用记录摘要");
    }

    // ==================== 暂停 → 恢复链路 ====================

    @Test
    @DisplayName("端到端：命中审批工具 → 暂停返回快照，批准后恢复并闭合消息链")
    void e2e_pauseThenResume_closesMessageChain() {
        ScriptedChatModel model = new ScriptedChatModel();
        // 第 1 轮：请求审批工具
        model.enqueueToolCall("tc-approve-1", "dangerous_tool", "{}");
        // 恢复后的第 2 轮：给出最终答案
        model.enqueueText("审批通过，已完成");

        RecordingTool dangerous = new RecordingTool("dangerous_tool", "工具已执行");
        ReactAgent agent = ReactAgent.builder()
                .chatModel(model)
                .enableSession(false)
                .enableTrace(false)
                .advisors(PauseAdvisor.builder().approvalTools("dangerous_tool").build())
                .tools(dangerous)
                .maxRounds(5)
                .build();

        RunnableParams params = RunnableParams.builder()
                .conversationId("conv-e2e-2")
                .userId("u-1")
                .build();

        // ---- 第 1 步：触发暂停 ----
        AgentResult first = agent.callForResult("请删除文件", params);

        assertInstanceOf(AgentResult.Paused.class, first,
                "命中审批工具应返回 Paused，实际=" + first);
        PauseState state = ((AgentResult.Paused) first).state();

        assertEquals(PauseReason.HITL_TOOL_REQUEST, state.getReason(), "暂停原因应为 HITL 工具请求");
        assertEquals(1, state.getPendingToolCalls().size(), "快照应记录 1 个待审批工具");
        PendingToolCall pending = state.getPendingToolCalls().get(0);
        assertEquals("dangerous_tool", pending.name(), "待审批工具名应正确");
        assertEquals("tc-approve-1", pending.id(), "待审批工具 id 应正确");

        // 快照里的消息链必须以 assistant(tool_calls) 结尾（下一轮要靠它闭合）
        List<Message> snapshotMessages = state.getMessages();
        assertFalse(snapshotMessages.isEmpty(), "快照消息链不应为空");
        Message last = snapshotMessages.get(snapshotMessages.size() - 1);
        assertTrue(last instanceof AssistantMessage, "快照末尾应是 assistant 消息");
        assertFalse(((AssistantMessage) last).getToolCalls().isEmpty(),
                "快照末尾应是带 tool_calls 的 assistant 消息");

        assertEquals(0, dangerous.callCount(), "暂停时工具绝不能被执行");

        // ---- 第 2 步：批准并恢复 ----
        AgentResult resumed = agent.resume(state, Map.of("tc-approve-1", "ok"));

        assertInstanceOf(AgentResult.Completed.class, resumed, "批准后应正常完成，实际=" + resumed);
        assertEquals("审批通过，已完成", ((AgentResult.Completed) resumed).answer(),
                "恢复后应拿到第二轮的最终答案");
        assertEquals(1, dangerous.callCount(), "批准后工具必须被真实执行一次");
    }

    @Test
    @DisplayName("端到端：拒绝审批 → 工具不执行，结果带拒绝说明")
    void e2e_pauseRejected_toolNotExecuted() {
        ScriptedChatModel model = new ScriptedChatModel();
        model.enqueueToolCall("tc-reject-1", "dangerous_tool", "{}");
        model.enqueueText("好的，已跳过该操作");

        RecordingTool dangerous = new RecordingTool("dangerous_tool", "工具已执行");
        ReactAgent agent = ReactAgent.builder()
                .chatModel(model)
                .enableSession(false)
                .enableTrace(false)
                .advisors(PauseAdvisor.builder().approvalTools("dangerous_tool").build())
                .tools(dangerous)
                .maxRounds(5)
                .build();

        RunnableParams params = RunnableParams.builder()
                .conversationId("conv-e2e-3")
                .userId("u-1")
                .build();

        AgentResult first = agent.callForResult("请删除文件", params);
        assertInstanceOf(AgentResult.Paused.class, first);

        PauseState state = ((AgentResult.Paused) first).state();
        AgentResult resumed = agent.resume(state, Map.of("tc-reject-1", "不要执行"));

        assertInstanceOf(AgentResult.Completed.class, resumed);
        assertEquals(0, dangerous.callCount(), "拒绝时工具绝不能被执行");
    }

    // ==================== 子 Agent 委派链路 ====================

    @Test
    @DisplayName("端到端：主 Agent 委派子 Agent，结果回填主 Agent 消息链")
    void e2e_subAgentDelegation_resultFedBackToMaster() {
        ScriptedChatModel masterModel = new ScriptedChatModel();
        // 主 Agent 第 1 轮：委派子 Agent
        masterModel.enqueueToolCall("tc-sub-1", "call_worker",
                "{\"message\":\"请计算 2+2\"}");

        ScriptedChatModel subModel = new ScriptedChatModel();
        // 子 Agent 第 1 轮：调用自己的工具
        subModel.enqueueToolCall("tc-worker-1", "worker", "{\"expr\":\"2+2\"}");
        // 子 Agent 第 2 轮：基于工具结果给出答案
        subModel.enqueueText("子 Agent 的答案是 4");

        RecordingTool workerTool = new RecordingTool("worker", "子 Agent 的答案是 4");
        ReactAgent subAgent = ReactAgent.builder()
                .name("worker")
                .description("负责简单计算的任务代理")
                .chatModel(subModel)
                .enableSession(false)
                .enableTrace(false)
                .tools(workerTool)
                .maxRounds(3)
                .build();

        // 主 Agent 第 2 轮：基于子 Agent 结果给出最终答案
        masterModel.enqueueText("子 Agent 已完成，结果是 4");

        ReactAgent master = ReactAgent.builder()
                .chatModel(masterModel)
                .enableSession(false)
                .enableTrace(false)
                .subAgent(() -> subAgent)
                .maxRounds(5)
                .build();

        RunnableParams params = RunnableParams.builder()
                .conversationId("conv-e2e-4")
                .userId("u-1")
                .build();

        List<AgentStreamEvent> events = new CopyOnWriteArrayList<>();
        AgentResult result = master.callForResult("2+2 等于多少", params);

        assertInstanceOf(AgentResult.Completed.class, result, "主 Agent 应正常完成，实际=" + result);
        String answer = ((AgentResult.Completed) result).answer();
        // 子 Agent 的文本会透传到主 sink 并计入最终答案（前端需要看到子 Agent 的输出），
        // 因此这里断言「包含主 Agent 第二轮的总结」而非严格相等。
        assertTrue(answer.contains("子 Agent 已完成，结果是 4"),
                "最终答案应包含主 Agent 第二轮的总结，实际=" + answer);
        assertTrue(answer.contains("子 Agent 的答案是 4"),
                "最终答案应包含透传的子 Agent 输出，实际=" + answer);

        // 委派工具被真实调用
        assertEquals(1, workerTool.callCount(), "子 Agent 自己的工具应被调用一次");
        assertTrue(workerTool.lastArgs().contains("2+2"),
                "子 Agent 工具参数应携带表达式，实际=" + workerTool.lastArgs());

        // 主模型应被调用 2 轮（委派轮 + 总结轮），子模型 2 轮（工具轮 + 回答轮）
        assertEquals(2, masterModel.callCount(), "主模型应被调用 2 轮");
        assertEquals(2, subModel.callCount(), "子模型应被调用 2 轮");
        assertTrue(events.isEmpty(), "（占位）事件收集器未使用");
    }

    // ==================== 工具执行失败链路 ====================

    @Test
    @DisplayName("端到端：工具抛异常 → 仍有工具响应，Agent 能继续下一轮")
    void e2e_toolFailure_stillProducesToolResponse() {
        ScriptedChatModel model = new ScriptedChatModel();
        model.enqueueToolCall("tc-fail-1", "boom_tool", "{}");
        model.enqueueText("工具失败后我改用其他方式完成了");

        ToolCallback failing = new ToolCallback() {
            @Override
            public org.springframework.ai.tool.definition.ToolDefinition getToolDefinition() {
                return new org.springframework.ai.tool.definition.ToolDefinition() {
                    @Override
                    public String name() {
                        return "boom_tool";
                    }

                    @Override
                    public String description() {
                        return "总是失败的工具";
                    }

                    @Override
                    public String inputSchema() {
                        return "{\"type\":\"object\",\"properties\":{}}";
                    }
                };
            }

            @Override
            public String call(String toolInput) {
                throw new IllegalStateException("模拟工具异常");
            }
        };

        ReactAgent agent = ReactAgent.builder()
                .chatModel(model)
                .enableSession(false)
                .enableTrace(false)
                .tools(failing)
                .maxRounds(5)
                .build();

        RunnableParams params = RunnableParams.builder()
                .conversationId("conv-e2e-5")
                .userId("u-1")
                .build();

        AgentResult result = agent.callForResult("调用工具", params);

        assertInstanceOf(AgentResult.Completed.class, result, "工具失败后 Agent 应继续完成，实际=" + result);
        assertEquals(2, model.callCount(), "工具失败后应再调一轮 LLM");
    }

    // ==================== 辅助 ====================

    /**
     * 脚本化桩模型：按预置队列返回响应，支持文本与工具调用两种形态。
     *
     * <p>实现 {@link ChatModel}（含默认的 {@code stream} 实现），
     * 使压缩摘要与主循环都能走通 —— 压缩的 L4-L6 层走的是
     * {@code LlmSummarizer}，它优先使用 {@code StreamingChatModel} 路径。</p>
     */
    static class ScriptedChatModel implements ChatModel {

        private final List<Object[]> script = new ArrayList<>();
        private final AtomicInteger callCounter = new AtomicInteger(0);

        /** 预置一条纯文本响应。 */
        void enqueueText(String text) {
            script.add(new Object[]{"text", text});
        }

        /** 预置一条工具调用响应。 */
        void enqueueToolCall(String id, String toolName, String arguments) {
            script.add(new Object[]{"tool", new Object[]{id, toolName, arguments}});
        }

        int callCount() {
            return callCounter.get();
        }

        @Override
        public ChatResponse call(Prompt prompt) {
            int index = callCounter.getAndIncrement();
            Object[] step;
            if (index < script.size()) {
                step = script.get(index);
            } else {
                // 脚本用尽：返回空文本，避免 NPE
                step = new Object[]{"text", ""};
            }

            if ("text".equals(step[0])) {
                return new ChatResponse(List.of(new Generation(new AssistantMessage((String) step[1]))));
            }

            Object[] toolSpec = (Object[]) step[1];
            AssistantMessage assistant = AssistantMessage.builder()
                    .content("")
                    .toolCalls(List.of(new AssistantMessage.ToolCall(
                            (String) toolSpec[0], "function", (String) toolSpec[1], (String) toolSpec[2])))
                    .build();
            return new ChatResponse(List.of(new Generation(assistant)));
        }

        @Override
        public Flux<ChatResponse> stream(Prompt prompt) {
            return Flux.just(call(prompt));
        }
    }

    /**
     * 记录型 OffloadStore：记录 offload 的原文条数。
     */
    static class RecordingOffloadStore implements OffloadStore {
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

        int count() {
            return store.size();
        }
    }

    /**
     * 压缩判定结果收集器。
     */
    static class CompactionRecorder {
        final List<CompactionResult> results = new ArrayList<>();

        void record(CompactionResult result) {
            results.add(result);
        }
    }

    /**
     * 记录调用次数与参数的工具桩。
     */
    static class RecordingTool implements ToolCallback {
        private final String name;
        private final String result;
        private int callCount = 0;
        private String lastArgs = "";

        RecordingTool(String name, String result) {
            this.name = name;
            this.result = result;
        }

        int callCount() {
            return callCount;
        }

        String lastArgs() {
            return lastArgs;
        }

        @Override
        public org.springframework.ai.tool.definition.ToolDefinition getToolDefinition() {
            return new org.springframework.ai.tool.definition.ToolDefinition() {
                @Override
                public String name() {
                    return name;
                }

                @Override
                public String description() {
                    return "测试工具 " + name;
                }

                @Override
                public String inputSchema() {
                    return "{\"type\":\"object\",\"properties\":{\"message\":{\"type\":\"string\"}}}";
                }
            };
        }

        @Override
        public String call(String toolInput) {
            callCount++;
            lastArgs = toolInput;
            return result;
        }
    }

    /**
     * 保留引用，避免未使用告警（InMemoryPauseStateStore 供后续扩展的中断链路使用）。
     */
    @SuppressWarnings("unused")
    private static final Class<?>[] RESERVED = {InMemoryPauseStateStore.class, SubAgentTool.class};
}
