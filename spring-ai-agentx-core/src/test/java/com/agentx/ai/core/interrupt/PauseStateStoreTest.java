package com.agentx.ai.core.interrupt;

import com.agentx.ai.core.model.PauseState;
import com.agentx.ai.core.model.PendingToolCall;
import com.agentx.ai.core.model.RunnableParams;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.UserMessage;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 暂停/恢复状态机单元测试。
 *
 * <p>覆盖三个部分：</p>
 * <ol>
 *   <li>{@link PauseState} —— 快照的构建、复制（{@code withChildren}）、字段保真；</li>
 *   <li>{@link InMemoryPauseStateStore} —— 存取、覆盖写、TTL 过期清理；</li>
 *   <li>{@link JdbcPauseStateStore} —— JSON 序列化/反序列化的往返保真（跨进程恢复的基础）；</li>
 *   <li>{@link SafePoint} —— 中断安全点的语义与风险分级。</li>
 * </ol>
 *
 * <p>这些是 HITL 与断点续跑的地基：状态存不下、存下来丢字段，恢复就无从谈起。</p>
 */
class PauseStateStoreTest {

    private static final String CONV = "conv-1";

    private RunnableParams params(String conversationId) {
        return RunnableParams.builder()
                .conversationId(conversationId)
                .userId("u-1")
                .build();
    }

    private PauseState.Builder baseBuilder() {
        return PauseState.builder()
                .params(params(CONV))
                .query("当前请求")
                .currentRound(3)
                .sessionId(42L)
                .totalPromptTokens(1000)
                .totalCompletionTokens(200)
                .messages(List.of(new UserMessage("请求"), new AssistantMessage("回复")))
                .pendingToolCalls(List.of(new PendingToolCall("tc-1", "ask_user", "{\"q\":\"?\"}")))
                .reason(PauseReason.HITL_TOOL_REQUEST)
                .safePoint(SafePoint.TOOL_EXECUTION)
                .interruptedAt(System.currentTimeMillis());
    }

    // ==================================================================
    // PauseState —— 快照构建与复制
    // ==================================================================
    @Nested
    @DisplayName("PauseState 快照")
    class PauseStateSnapshot {

        @Test
        @DisplayName("构建后各字段原样保留")
        void builder_preservesAllFields() {
            PauseState state = baseBuilder().build();

            assertEquals(3, state.getCurrentRound());
            assertEquals(42L, state.getSessionId());
            assertEquals(1000L, state.getTotalPromptTokens());
            assertEquals(200L, state.getTotalCompletionTokens());
            assertEquals("当前请求", state.getQuery());
            assertEquals(PauseReason.HITL_TOOL_REQUEST, state.getReason());
            assertEquals(SafePoint.TOOL_EXECUTION, state.getSafePoint());
            assertEquals(2, state.getMessages().size());
            assertEquals(1, state.getPendingToolCalls().size());
            assertEquals("tc-1", state.getPendingToolCalls().get(0).id());
        }

        @Test
        @DisplayName("pendingToolCalls 为 null 时返回空列表而非 null")
        void pendingToolCalls_null_returnsEmptyList() {
            PauseState state = PauseState.builder().params(params(CONV)).build();

            assertNotNull(state.getPendingToolCalls(), "调用方不应处理 null");
            assertTrue(state.getPendingToolCalls().isEmpty());
        }

        @Test
        @DisplayName("withChildren 复制快照并附加子 Agent 快照，其余字段保持不变")
        void withChildren_copiesSnapshotAndAttachesChildren() {
            PauseState child = PauseState.builder()
                    .params(params("conv-child"))
                    .currentRound(1)
                    .agentKey("researcher")
                    .parentToolCallId("tc-parent")
                    .build();
            PauseState original = baseBuilder().build();

            PauseState updated = original.withChildren(List.of(child));

            assertEquals(1, updated.getChildren().size(), "应附加 1 个子 Agent 快照");
            assertEquals("researcher", updated.getChildren().get(0).getAgentKey());
            assertEquals(3, updated.getCurrentRound(), "原有字段应保持不变");
            assertEquals("当前请求", updated.getQuery());
            assertEquals(original.getMessages().size(), updated.getMessages().size());
        }

        @Test
        @DisplayName("withChildren 不修改原快照（不可变语义）")
        void withChildren_doesNotMutateOriginal() {
            PauseState original = baseBuilder().build();

            original.withChildren(List.of(PauseState.builder().params(params("c2")).build()));

            assertTrue(original.getChildren() == null || original.getChildren().isEmpty(),
                    "原快照不应被 withChildren 修改");
        }
    }

    // ==================================================================
    // InMemoryPauseStateStore —— 存取与 TTL
    // ==================================================================
    @Nested
    @DisplayName("InMemoryPauseStateStore")
    class InMemoryStore {

        @Test
        @DisplayName("保存后可按 conversationId 读回")
        void saveAndFind_returnsState() {
            InMemoryPauseStateStore store = new InMemoryPauseStateStore();
            PauseState state = baseBuilder().build();

            store.save(state);
            PauseState loaded = store.findByConversationId(CONV);

            assertNotNull(loaded, "保存后应能读回");
            assertEquals(3, loaded.getCurrentRound());
            assertEquals("当前请求", loaded.getQuery());
        }

        @Test
        @DisplayName("同 conversationId 二次保存为覆盖写")
        void save_twice_overwrites() {
            InMemoryPauseStateStore store = new InMemoryPauseStateStore();

            store.save(baseBuilder().currentRound(1).build());
            store.save(baseBuilder().currentRound(9).build());

            PauseState loaded = store.findByConversationId(CONV);
            assertEquals(9, loaded.getCurrentRound(), "后写入的应覆盖先写入的");
        }

        @Test
        @DisplayName("不存在的 conversationId 返回 null")
        void findByConversationId_notFound_returnsNull() {
            InMemoryPauseStateStore store = new InMemoryPauseStateStore();

            assertNull(store.findByConversationId("not-exist"));
            assertFalse(store.exists("not-exist"));
        }

        @Test
        @DisplayName("delete 返回是否实际删除（用于并发恢复的 CAS）")
        void delete_returnsWhetherRemoved() {
            InMemoryPauseStateStore store = new InMemoryPauseStateStore();
            store.save(baseBuilder().build());

            assertTrue(store.delete(CONV), "状态存在时删除应返回 true");
            assertFalse(store.delete(CONV), "状态已删除时再次删除应返回 false");
            assertFalse(store.exists(CONV));
        }

        @Test
        @DisplayName("删除不存在的 conversationId 返回 false")
        void delete_notFound_returnsFalse() {
            assertFalse(new InMemoryPauseStateStore().delete("not-exist"));
        }

        @Test
        @DisplayName("params.conversationId 为 null 时保存抛出 IllegalArgumentException")
        void save_nullConversationId_throws() {
            InMemoryPauseStateStore store = new InMemoryPauseStateStore();
            PauseState state = PauseState.builder().params(RunnableParams.empty()).build();

            assertThrows(IllegalArgumentException.class, () -> store.save(state),
                    "缺 conversationId 时无法定位状态，必须显式失败");
        }

        @Test
        @DisplayName("interruptedAt 为 0 的状态永不过期")
        void deleteExpired_zeroTimestamp_neverExpires() throws InterruptedException {
            InMemoryPauseStateStore store = new InMemoryPauseStateStore(1L); // TTL 1 毫秒
            store.save(baseBuilder().interruptedAt(0).build());

            Thread.sleep(20);
            assertEquals(0, store.deleteExpired(), "interruptedAt=0 表示永不过期");
            assertTrue(store.exists(CONV));
        }

        @Test
        @DisplayName("超过 TTL 的状态被清理，新鲜的保留")
        void deleteExpired_removesStaleState() throws InterruptedException {
            // TTL 2 秒：过期态设为 5 秒前，新鲜态为当前时间
            InMemoryPauseStateStore store = new InMemoryPauseStateStore(2000L);
            store.save(PauseState.builder()
                    .params(params("conv-old"))
                    .interruptedAt(System.currentTimeMillis() - 5000)
                    .build());
            store.save(PauseState.builder()
                    .params(params("conv-new"))
                    .interruptedAt(System.currentTimeMillis())
                    .build());

            Thread.sleep(20);
            assertEquals(1, store.deleteExpired(), "过期的应被清理，新鲜的保留");
            assertFalse(store.exists("conv-old"));
            assertTrue(store.exists("conv-new"));
        }

        @Test
        @DisplayName("TTL 必须为正数")
        void constructor_nonPositiveTtl_throws() {
            assertThrows(IllegalArgumentException.class, () -> new InMemoryPauseStateStore(0));
            assertThrows(IllegalArgumentException.class, () -> new InMemoryPauseStateStore(-1));
        }

        @Test
        @DisplayName("null 参数的查询方法不抛异常")
        void nullArguments_areSafe() {
            InMemoryPauseStateStore store = new InMemoryPauseStateStore();

            assertNull(store.findByConversationId(null));
            assertFalse(store.exists(null));
            assertFalse(store.delete(null));
        }
    }

    // ==================================================================
    // JdbcPauseStateStore —— JSON 序列化往返
    // ==================================================================
    @Nested
    @DisplayName("JdbcPauseStateStore 序列化")
    class JdbcSerialization {

        @Test
        @DisplayName("快照序列化后再反序列化，关键字段完全保真")
        void roundTrip_preservesKeyFields() throws Exception {
            PauseState original = baseBuilder()
                    .interruptMessage("用户主动中断")
                    .agentKey("master")
                    .parentToolCallId("tc-parent")
                    .build();

            String json = JdbcPauseStateStore.toJson(original);
            PauseState restored = JdbcPauseStateStore.fromJson(json);

            assertEquals(3, restored.getCurrentRound());
            assertEquals(42L, restored.getSessionId());
            assertEquals(1000L, restored.getTotalPromptTokens());
            assertEquals(200L, restored.getTotalCompletionTokens());
            assertEquals("当前请求", restored.getQuery());
            assertEquals("用户主动中断", restored.getInterruptMessage());
            assertEquals(PauseReason.HITL_TOOL_REQUEST, restored.getReason());
            assertEquals(SafePoint.TOOL_EXECUTION, restored.getSafePoint());
            assertEquals("master", restored.getAgentKey());
            assertEquals("tc-parent", restored.getParentToolCallId());
            assertEquals(1, restored.getPendingToolCalls().size());
            assertEquals("tc-1", restored.getPendingToolCalls().get(0).id());
            assertEquals("ask_user", restored.getPendingToolCalls().get(0).name());
            assertEquals("{\"q\":\"?\"}", restored.getPendingToolCalls().get(0).arguments());
            assertEquals(CONV, restored.getParams().getConversationId());
            assertEquals("u-1", restored.getParams().getUserId());
        }

        @Test
        @DisplayName("消息链（含 tool_calls 与 tool 响应）往返后结构保真")
        void roundTrip_preservesMessageChain() throws Exception {
            List<Message> messages = new ArrayList<>();
            messages.add(new UserMessage("用户请求"));
            messages.add(AssistantMessage.builder()
                    .content("准备调用工具")
                    .toolCalls(List.of(new AssistantMessage.ToolCall(
                            "tc-1", "function", "search", "{\"q\":\"AI\"}")))
                    .build());
            messages.add(ToolResponseMessage.builder()
                    .responses(List.of(new ToolResponseMessage.ToolResponse(
                            "tc-1", "search", "检索结果")))
                    .build());
            messages.add(new AssistantMessage("最终回复"));

            PauseState original = PauseState.builder()
                    .params(params(CONV))
                    .messages(messages)
                    .build();

            PauseState restored = JdbcPauseStateStore.fromJson(JdbcPauseStateStore.toJson(original));

            assertEquals(4, restored.getMessages().size(),
                    "消息条数应保持，实际=" + restored.getMessages().size());

            AssistantMessage assistant = (AssistantMessage) restored.getMessages().get(1);
            assertEquals(1, assistant.getToolCalls().size(), "tool_calls 应保留");
            assertEquals("search", assistant.getToolCalls().get(0).name());
            assertEquals("{\"q\":\"AI\"}", assistant.getToolCalls().get(0).arguments());

            ToolResponseMessage toolResp = (ToolResponseMessage) restored.getMessages().get(2);
            assertEquals("tc-1", toolResp.getResponses().get(0).id(), "tool 响应 id 必须保留");
            assertEquals("检索结果", toolResp.getResponses().get(0).responseData());
        }

        @Test
        @DisplayName("子 Agent 快照递归序列化后保真")
        void roundTrip_preservesChildren() throws Exception {
            PauseState child = PauseState.builder()
                    .params(params("conv-child"))
                    .currentRound(2)
                    .agentKey("researcher")
                    .parentToolCallId("tc-parent")
                    .build();
            PauseState master = baseBuilder().children(List.of(child)).build();

            PauseState restored = JdbcPauseStateStore.fromJson(JdbcPauseStateStore.toJson(master));

            assertEquals(1, restored.getChildren().size());
            assertEquals("researcher", restored.getChildren().get(0).getAgentKey());
            assertEquals(2, restored.getChildren().get(0).getCurrentRound());
        }

        @Test
        @DisplayName("reason 为 null（旧版本数据）时反序列化不抛异常")
        void roundTrip_nullReason_isTolerated() throws Exception {
            PauseState original = PauseState.builder().params(params(CONV)).build();

            PauseState restored = JdbcPauseStateStore.fromJson(JdbcPauseStateStore.toJson(original));

            assertNull(restored.getReason(), "旧数据无 reason，应保持 null（上层按 HITL 处理）");
        }

        @Test
        @DisplayName("非法 JSON 反序列化抛出异常（由调用方决定降级）")
        void fromJson_invalidJson_throws() {
            assertThrows(Exception.class, () -> JdbcPauseStateStore.fromJson("{not-json"));
        }
    }

    // ==================================================================
    // SafePoint —— 安全点语义
    // ==================================================================
    @Test
    @DisplayName("SafePoint 三个状态值齐全且顺序符合状态机定义")
    void safePoint_hasThreeStates() {
        assertEquals(3, SafePoint.values().length);
        assertEquals(SafePoint.INIT, SafePoint.values()[0], "INIT 是初始状态");
        assertEquals(SafePoint.LLM_STREAMING, SafePoint.values()[1]);
        assertEquals(SafePoint.TOOL_EXECUTION, SafePoint.values()[2]);
    }

    @Test
    @DisplayName("PauseReason 区分 HITL 与用户中断两类场景")
    void pauseReason_distinguishesTwoScenarios() {
        assertEquals(2, PauseReason.values().length);
        assertEquals(PauseReason.HITL_TOOL_REQUEST, PauseReason.valueOf("HITL_TOOL_REQUEST"));
        assertEquals(PauseReason.USER_INTERRUPT, PauseReason.valueOf("USER_INTERRUPT"));
    }
}
