package com.agentx.ai.core.context.compress;

import com.agentx.ai.core.context.ContextPolicy;
import com.agentx.ai.core.context.TokenEstimator;
import com.agentx.ai.core.context.compress.strategy.CurrentRoundLargeMsgStrategy;
import com.agentx.ai.core.context.compress.strategy.CurrentRoundOverallStrategy;
import com.agentx.ai.core.context.compress.strategy.HistoricalRoundSummaryStrategy;
import com.agentx.ai.core.context.compress.strategy.HistoricalToolListStrategy;
import com.agentx.ai.core.context.compress.strategy.LargeMsgOffloadNoKeepStrategy;
import com.agentx.ai.core.context.compress.strategy.LargeMsgOffloadWithKeepStrategy;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ChatModel;

import java.util.ArrayList;
import java.util.List;

import static com.agentx.ai.core.context.compress.CompressionTestSupport.assistant;
import static com.agentx.ai.core.context.compress.CompressionTestSupport.assistantWithToolCalls;
import static com.agentx.ai.core.context.compress.CompressionTestSupport.textOf;
import static com.agentx.ai.core.context.compress.CompressionTestSupport.toolResponse;
import static com.agentx.ai.core.context.compress.CompressionTestSupport.user;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 6 层渐进式压缩策略（L1-L6）单元测试。
 *
 * <p>策略分工：</p>
 * <table border="1">
 *   <caption>压缩层级</caption>
 *   <tr><th>层</th><th>策略</th><th>是否调 LLM</th><th>作用区域</th></tr>
 *   <tr><td>L1</td><td>HistoricalToolListStrategy</td><td>否</td><td>历史区连续工具段</td></tr>
 *   <tr><td>L2</td><td>LargeMsgOffloadWithKeepStrategy</td><td>否</td><td>历史区大消息</td></tr>
 *   <tr><td>L3</td><td>LargeMsgOffloadNoKeepStrategy</td><td>否</td><td>放宽到最新 tool_call 之前</td></tr>
 *   <tr><td>L4</td><td>HistoricalRoundSummaryStrategy</td><td>是</td><td>历史轮次</td></tr>
 *   <tr><td>L5</td><td>CurrentRoundLargeMsgStrategy</td><td>是</td><td>当前轮大消息</td></tr>
 *   <tr><td>L6</td><td>CurrentRoundOverallStrategy</td><td>是</td><td>当前轮整体</td></tr>
 * </table>
 *
 * <p>核心不变量：<b>策略只压缩自己负责的区域，且绝不破坏 tool_calls → tool_response 的配对关系</b>。
 * 配对被破坏会让下一轮 LLM API 直接返回 400。</p>
 */
class CompressionStrategyTest {

    private static final String CONV = "conv-1";
    private static final long SESSION = 1L;
    private static final String USER = "u-1";

    /** 生成一段指定长度的 ASCII 文本（token 估算 ≈ len/3*1.2）。 */
    private static String ascii(int len) {
        return "x".repeat(len);
    }

    private CompressionContext ctx(List<Message> messages, ContextPolicy policy,
                                   ChatModel chatModel, OffloadStore offloadStore) {
        return new CompressionContext(messages, "当前请求", CONV, SESSION, USER,
                policy, chatModel, offloadStore);
    }

    // ==================================================================
    // L1 —— 历史工具调用列表压缩（规则型，不调 LLM）
    // ==================================================================
    @Nested
    @DisplayName("L1 HistoricalToolListStrategy")
    class L1HistoricalToolList {

        @Test
        @DisplayName("历史区连续工具段达到阈值时被替换为单条摘要消息")
        void l1_consecutiveToolRun_compressedToSingleSummary() {
            // 6 条工具消息（3 对 assistant(tool_calls)+tool），满足 minConsecutiveToolMessages=6
            List<Message> messages = new ArrayList<>();
            messages.add(CompressionTestSupport.system("系统提示"));
            messages.addAll(CompressionTestSupport.toolRun(3, "tc-", "工具返回内容"));
            messages.add(user("当前请求"));
            messages.add(assistant("最终回复"));

            CompressionTestSupport.RecordingOffloadStore store = new CompressionTestSupport.RecordingOffloadStore();
            ContextPolicy policy = ContextPolicy.builder()
                    .lastKeep(0)
                    .minConsecutiveToolMessages(6)
                    .minCompressionTokens(1)
                    .build();

            boolean compressed = new HistoricalToolListStrategy()
                    .tryCompress(ctx(messages, policy, null, store));

            assertTrue(compressed, "连续工具段达到阈值应触发压缩");
            assertEquals(4, messages.size(),
                    "6 条工具消息应被压缩为 1 条摘要，原始 9 条 → 4 条，实际=" + messages.size());
            assertTrue(textOf(messages.get(1)).startsWith("[历史工具调用记录]"),
                    "压缩产物应为工具调用记录摘要，实际=" + textOf(messages.get(1)));
            assertTrue(textOf(messages.get(1)).contains("tool_0"), "摘要应保留工具名");
            assertEquals(1, store.offloadCount(), "被压缩的原文段应整体 offload 以便 context_reload 回溯");
            assertEquals(6, store.original("uuid-1").size(), "offload 的应是被替换掉的整段工具消息");
        }

        @Test
        @DisplayName("连续工具段条数不足时不触发压缩")
        void l1_toolRunTooShort_notCompressed() {
            List<Message> messages = new ArrayList<>();
            messages.addAll(CompressionTestSupport.toolRun(2, "tc-", "工具返回内容")); // 仅 4 条工具消息
            messages.add(user("当前请求"));

            ContextPolicy policy = ContextPolicy.builder()
                    .lastKeep(0)
                    .minConsecutiveToolMessages(6)
                    .minCompressionTokens(1)
                    .build();

            boolean compressed = new HistoricalToolListStrategy()
                    .tryCompress(ctx(messages, policy, null, new CompressionTestSupport.RecordingOffloadStore()));

            assertFalse(compressed, "工具消息条数未达阈值不应压缩");
            assertEquals(5, messages.size(), "未压缩时消息列表保持原样");
        }

        @Test
        @DisplayName("工具段 token 总量不足时不触发压缩")
        void l1_toolRunTokensTooLow_notCompressed() {
            List<Message> messages = new ArrayList<>();
            messages.addAll(CompressionTestSupport.toolRun(3, "tc-", "短")); // token 总量很低
            messages.add(user("当前请求"));

            ContextPolicy policy = ContextPolicy.builder()
                    .lastKeep(0)
                    .minConsecutiveToolMessages(6)
                    .minCompressionTokens(1_000_000)
                    .build();

            boolean compressed = new HistoricalToolListStrategy()
                    .tryCompress(ctx(messages, policy, null, new CompressionTestSupport.RecordingOffloadStore()));

            assertFalse(compressed, "token 总量未达阈值不应压缩");
        }

        @Test
        @DisplayName("无任何工具消息时不触发压缩")
        void l1_noToolMessages_notCompressed() {
            List<Message> messages = new ArrayList<>();
            messages.add(user("请求1"));
            messages.add(assistant("回复1"));
            messages.add(user("请求2"));

            ContextPolicy policy = ContextPolicy.builder()
                    .lastKeep(0)
                    .minConsecutiveToolMessages(6)
                    .minCompressionTokens(1)
                    .build();

            boolean compressed = new HistoricalToolListStrategy()
                    .tryCompress(ctx(messages, policy, null, new CompressionTestSupport.RecordingOffloadStore()));

            assertFalse(compressed);
        }
    }

    // ==================================================================
    // L2 —— 历史区大消息 offload（规则型，不调 LLM）
    // ==================================================================
    @Nested
    @DisplayName("L2 LargeMsgOffloadWithKeepStrategy")
    class L2OffloadWithKeep {

        @Test
        @DisplayName("历史区超大消息被替换为预览 + offload 引用")
        void l2_largeMessage_replacedWithPreview() {
            List<Message> messages = new ArrayList<>();
            messages.add(user(ascii(400)));
            messages.add(assistant("短回复"));
            messages.add(user("当前请求"));

            CompressionTestSupport.RecordingOffloadStore store = new CompressionTestSupport.RecordingOffloadStore();
            ContextPolicy policy = ContextPolicy.builder()
                    .lastKeep(0)
                    .largePayloadTokens(10)
                    .offloadPreviewChars(20)
                    .build();

            boolean compressed = new LargeMsgOffloadWithKeepStrategy()
                    .tryCompress(ctx(messages, policy, null, store));

            assertTrue(compressed, "历史区超大消息应触发 offload");
            assertInstanceOf(UserMessage.class, messages.get(0), "替换后应保持原消息 role");
            String preview = textOf(messages.get(0));
            assertTrue(preview.contains("[内容已 offload"), "预览应带有 offload 标记，实际=" + preview);
            assertTrue(preview.contains("uuid=uuid-1"), "预览应带 uuid 以便 context_reload，实际=" + preview);
            assertTrue(preview.length() < 400, "预览长度应远小于原文");
            assertEquals(1, store.offloadCount(), "原文应被 offload 保存");
            assertEquals(ascii(400), textOf(store.original("uuid-1").get(0)), "offload 的应是完整原文");
        }

        @Test
        @DisplayName("消息未超阈值时不触发 offload")
        void l2_smallMessage_notOffloaded() {
            List<Message> messages = new ArrayList<>();
            messages.add(user("短"));
            messages.add(assistant("短回复"));
            messages.add(user("当前请求"));

            ContextPolicy policy = ContextPolicy.builder()
                    .lastKeep(0)
                    .largePayloadTokens(10_000)
                    .offloadPreviewChars(20)
                    .build();

            boolean compressed = new LargeMsgOffloadWithKeepStrategy()
                    .tryCompress(ctx(messages, policy, null, new CompressionTestSupport.RecordingOffloadStore()));

            assertFalse(compressed);
            assertEquals("短", textOf(messages.get(0)));
        }

        @Test
        @DisplayName("含 tool_calls 的 assistant 消息不被 offload（避免破坏配对）")
        void l2_assistantWithToolCalls_skipped() {
            List<Message> messages = new ArrayList<>();
            messages.add(assistantWithToolCalls("tc-0", "search", "{\"q\":\"x\"}"));
            messages.add(user("当前请求"));

            ContextPolicy policy = ContextPolicy.builder()
                    .lastKeep(0)
                    .largePayloadTokens(1)
                    .offloadPreviewChars(20)
                    .build();

            boolean compressed = new LargeMsgOffloadWithKeepStrategy()
                    .tryCompress(ctx(messages, policy, null, new CompressionTestSupport.RecordingOffloadStore()));

            assertFalse(compressed, "含 tool_calls 的消息必须保持原样，否则 tool 响应会变孤儿");
        }

        @Test
        @DisplayName("offload 存储不可用时仍完成替换，仅缺少 uuid 引用")
        void l2_noOffloadStore_stillReplaced() {
            List<Message> messages = new ArrayList<>();
            messages.add(user(ascii(400)));
            messages.add(assistant("短回复"));
            messages.add(user("当前请求"));

            ContextPolicy policy = ContextPolicy.builder()
                    .lastKeep(0)
                    .largePayloadTokens(10)
                    .offloadPreviewChars(20)
                    .build();

            boolean compressed = new LargeMsgOffloadWithKeepStrategy()
                    .tryCompress(ctx(messages, policy, null, null));

            assertTrue(compressed);
            assertTrue(textOf(messages.get(0)).contains("[内容已 offload"),
                    "无存储时也应走 offload 替换路径（无 uuid 后缀）");
            assertFalse(textOf(messages.get(0)).contains("uuid="), "无存储时不应出现 uuid 引用");
        }
    }

    // ==================================================================
    // L3 —— 放宽边界的大消息 offload（规则型，不调 LLM）
    // ==================================================================
    @Nested
    @DisplayName("L3 LargeMsgOffloadNoKeepStrategy")
    class L3OffloadNoKeep {

        @Test
        @DisplayName("当前轮已消费的大工具结果被 offload")
        void l3_seenLargeToolResult_offloaded() {
            List<Message> messages = new ArrayList<>();
            messages.add(user("当前请求"));
            messages.add(toolResponse("tc-0", "read_file", ascii(400)));
            messages.add(assistantWithToolCalls("tc-1", "grep", "{}"));

            CompressionTestSupport.RecordingOffloadStore store = new CompressionTestSupport.RecordingOffloadStore();
            ContextPolicy policy = ContextPolicy.builder()
                    .lastKeep(0)
                    .largePayloadTokens(10)
                    .offloadPreviewChars(20)
                    .build();

            boolean compressed = new LargeMsgOffloadNoKeepStrategy()
                    .tryCompress(ctx(messages, policy, null, store));

            assertTrue(compressed, "最新 tool_call 之前的大工具结果应被 offload");
            assertInstanceOf(ToolResponseMessage.class, messages.get(1), "应保持 ToolResponseMessage 类型");
            ToolResponseMessage trm = (ToolResponseMessage) messages.get(1);
            assertEquals("tc-0", trm.getResponses().get(0).id(), "tool 响应 id 必须保留");
            assertEquals("read_file", trm.getResponses().get(0).name(), "tool 响应 name 必须保留");
            assertTrue(trm.getResponses().get(0).responseData().contains("[内容已 offload"),
                    "响应内容应被替换为预览");
        }

        @Test
        @DisplayName("LLM 正在等待的最新工具结果不被 offload")
        void l3_pendingToolResult_protected() {
            List<Message> messages = new ArrayList<>();
            messages.add(user("当前请求"));
            messages.add(assistantWithToolCalls("tc-0", "grep", "{}"));
            messages.add(toolResponse("tc-0", "grep", ascii(400)));

            ContextPolicy policy = ContextPolicy.builder()
                    .lastKeep(0)
                    .largePayloadTokens(10)
                    .offloadPreviewChars(20)
                    .build();

            boolean compressed = new LargeMsgOffloadNoKeepStrategy()
                    .tryCompress(ctx(messages, policy, null, new CompressionTestSupport.RecordingOffloadStore()));

            assertFalse(compressed, "LLM 下一轮正在等待的工具结果必须保留原文");
            assertEquals(ascii(400),
                    ((ToolResponseMessage) messages.get(2)).getResponses().get(0).responseData(),
                    "受保护的工具结果内容不应被改动");
        }

        @Test
        @DisplayName("L3 的扫描边界比 L2 更宽：同一场景 L2 不触发而 L3 触发")
        void l3_boundaryWiderThanL2() {
            List<Message> messages = new ArrayList<>();
            messages.add(user("当前请求"));
            messages.add(toolResponse("tc-0", "read_file", ascii(400)));
            messages.add(assistantWithToolCalls("tc-1", "grep", "{}"));

            ContextPolicy policy = ContextPolicy.builder()
                    .lastKeep(0)
                    .largePayloadTokens(10)
                    .offloadPreviewChars(20)
                    .build();

            boolean l2 = new LargeMsgOffloadWithKeepStrategy()
                    .tryCompress(ctx(messages, policy, null, new CompressionTestSupport.RecordingOffloadStore()));
            boolean l3 = new LargeMsgOffloadNoKeepStrategy()
                    .tryCompress(ctx(messages, policy, null, new CompressionTestSupport.RecordingOffloadStore()));

            assertFalse(l2, "L2 受 lastKeep 保护，当前轮的大工具结果不在其扫描区内");
            assertTrue(l3, "L3 放宽边界到最新 tool_call 之前，应覆盖该消息");
        }
    }

    // ==================================================================
    // L4 —— 历史轮次 LLM 摘要
    // ==================================================================
    @Nested
    @DisplayName("L4 HistoricalRoundSummaryStrategy")
    class L4RoundSummary {

        /** 构造「user → 工具调用 → 最终回复」的历史轮次 + 一个当前轮。 */
        private List<Message> historyWithOneCompressibleRound() {
            List<Message> messages = new ArrayList<>();
            messages.add(user("历史问题"));
            messages.add(assistantWithToolCalls("tc-0", "search", "{\"q\":\"x\"}"));
            messages.add(toolResponse("tc-0", "search", "检索结果"));
            messages.add(assistant("历史回答"));
            messages.add(user("当前请求"));
            messages.add(assistant("当前回答"));
            return messages;
        }

        @Test
        @DisplayName("历史轮次被替换为单条摘要消息，原文被 offload")
        void l4_historyRound_summarized() {
            List<Message> messages = historyWithOneCompressibleRound();
            CompressionTestSupport.StubChatModel model = new CompressionTestSupport.StubChatModel("这是历史摘要");
            CompressionTestSupport.RecordingOffloadStore store = new CompressionTestSupport.RecordingOffloadStore();

            ContextPolicy policy = ContextPolicy.builder().maxLlmCompressionCount(3).build();

            boolean compressed = new HistoricalRoundSummaryStrategy(new LlmSummarizer(model))
                    .tryCompress(ctx(messages, policy, model, store));

            assertTrue(compressed, "含工具调用的历史轮次应被摘要压缩");
            // 原 6 条 → 历史轮次 3 条（user + tool_calls + tool + 最终回复中的后 3 条）被替换为 1 条摘要
            assertEquals(4, messages.size(),
                    "历史轮次应压缩为 1 条摘要，实际=" + messages.size());
            assertTrue(textOf(messages.get(1)).startsWith("[历史轮次摘要]"),
                    "压缩产物应为轮次摘要，实际=" + textOf(messages.get(1)));
            assertTrue(textOf(messages.get(1)).contains("这是历史摘要"), "摘要应包含 LLM 返回内容");
            assertEquals(1, store.offloadCount(), "历史原文应被 offload 以便回溯");
            assertEquals(4, store.original("uuid-1").size(),
                    "offload 的应是该轮全部消息（含 user 原话），实际=" + store.original("uuid-1").size());
            assertEquals(1, model.calls().size(), "应恰好调用一次 LLM");
            assertTrue(model.calls().get(0).contains("历史问题"),
                    "摘要 prompt 应带上该轮原文，实际=" + model.calls().get(0));
        }

        @Test
        @DisplayName("保留当前 user 原话，不被摘要覆盖")
        void l4_currentUserMessagePreserved() {
            List<Message> messages = historyWithOneCompressibleRound();
            CompressionTestSupport.StubChatModel model = new CompressionTestSupport.StubChatModel("摘要");

            boolean compressed = new HistoricalRoundSummaryStrategy(new LlmSummarizer(model))
                    .tryCompress(ctx(messages, ContextPolicy.builder().build(), model,
                            new CompressionTestSupport.RecordingOffloadStore()));

            assertTrue(compressed);
            assertEquals("当前请求", textOf(messages.get(2)), "当前轮 user 原话必须原样保留");
            assertEquals("当前回答", textOf(messages.get(3)), "当前轮 assistant 回复必须原样保留");
        }

        @Test
        @DisplayName("单次压缩最多处理 maxLlmCompressionCount 个轮次")
        void l4_respectsMaxLlmCompressionCount() {
            List<Message> messages = new ArrayList<>();
            for (int r = 1; r <= 3; r++) {
                messages.add(user("历史问题" + r));
                messages.add(assistantWithToolCalls("tc-" + r, "search", "{}"));
                messages.add(toolResponse("tc-" + r, "search", "结果"));
                messages.add(assistant("历史回答" + r));
            }
            messages.add(user("当前请求"));
            messages.add(assistant("当前回答"));

            CompressionTestSupport.StubChatModel model = new CompressionTestSupport.StubChatModel("摘要");
            ContextPolicy policy = ContextPolicy.builder().maxLlmCompressionCount(1).build();

            boolean compressed = new HistoricalRoundSummaryStrategy(new LlmSummarizer(model))
                    .tryCompress(ctx(messages, policy, model,
                            new CompressionTestSupport.RecordingOffloadStore()));

            assertTrue(compressed);
            assertEquals(1, model.calls().size(),
                    "maxLlmCompressionCount=1 时只应调用一次 LLM，实际=" + model.calls().size());
        }

        @Test
        @DisplayName("LLM 摘要失败时降级：不压缩、不抛异常")
        void l4_llmFails_degradesGracefully() {
            List<Message> messages = historyWithOneCompressibleRound();
            CompressionTestSupport.FailingChatModel model = new CompressionTestSupport.FailingChatModel();

            boolean compressed = new HistoricalRoundSummaryStrategy(new LlmSummarizer(model))
                    .tryCompress(ctx(messages, ContextPolicy.builder().build(), model,
                            new CompressionTestSupport.RecordingOffloadStore()));

            assertFalse(compressed, "LLM 失败时不应压缩（消息必须保持原样交给下一层策略）");
            assertEquals(6, messages.size(), "降级路径不应改动消息列表");
        }

        @Test
        @DisplayName("LLM 返回空摘要时不压缩")
        void l4_emptySummary_notCompressed() {
            List<Message> messages = historyWithOneCompressibleRound();
            CompressionTestSupport.StubChatModel model = new CompressionTestSupport.StubChatModel("");

            boolean compressed = new HistoricalRoundSummaryStrategy(new LlmSummarizer(model))
                    .tryCompress(ctx(messages, ContextPolicy.builder().build(), model,
                            new CompressionTestSupport.RecordingOffloadStore()));

            assertFalse(compressed);
            assertEquals(6, messages.size());
        }

        @Test
        @DisplayName("没有历史轮次时不压缩")
        void l4_noHistoryRound_notCompressed() {
            List<Message> messages = new ArrayList<>();
            messages.add(user("当前请求"));
            messages.add(assistant("当前回答"));

            CompressionTestSupport.StubChatModel model = new CompressionTestSupport.StubChatModel("摘要");

            boolean compressed = new HistoricalRoundSummaryStrategy(new LlmSummarizer(model))
                    .tryCompress(ctx(messages, ContextPolicy.builder().build(), model,
                            new CompressionTestSupport.RecordingOffloadStore()));

            assertFalse(compressed);
        }
    }

    // ==================================================================
    // L5 —— 当前轮大消息 LLM 摘要
    // ==================================================================
    @Nested
    @DisplayName("L5 CurrentRoundLargeMsgStrategy")
    class L5CurrentRoundLargeMsg {

        @Test
        @DisplayName("当前轮超大工具结果被 LLM 摘要替换，且保持 ToolResponse 结构")
        void l5_largeToolResult_summarizedPreservingRole() {
            List<Message> messages = new ArrayList<>();
            messages.add(user("当前请求"));
            messages.add(toolResponse("tc-0", "read_file", ascii(400)));

            CompressionTestSupport.StubChatModel model = new CompressionTestSupport.StubChatModel("精简结果");
            CompressionTestSupport.RecordingOffloadStore store = new CompressionTestSupport.RecordingOffloadStore();
            ContextPolicy policy = ContextPolicy.builder()
                    .largePayloadTokens(10)
                    .maxLlmCompressionCount(3)
                    .build();

            boolean compressed = new CurrentRoundLargeMsgStrategy(new LlmSummarizer(model))
                    .tryCompress(ctx(messages, policy, model, store));

            assertTrue(compressed, "当前轮超大消息应触发 LLM 摘要");
            assertInstanceOf(ToolResponseMessage.class, messages.get(1), "必须保持 ToolResponseMessage 类型");
            ToolResponseMessage trm = (ToolResponseMessage) messages.get(1);
            assertEquals("tc-0", trm.getResponses().get(0).id(), "tool 响应 id 必须保留");
            assertEquals("read_file", trm.getResponses().get(0).name(), "tool 响应 name 必须保留");
            assertTrue(trm.getResponses().get(0).responseData().contains("精简结果"),
                    "响应内容应替换为摘要");
            assertEquals(1, store.offloadCount(), "原文应被 offload");
        }

        @Test
        @DisplayName("当前轮消息未超阈值时不压缩")
        void l5_smallMessage_notCompressed() {
            List<Message> messages = new ArrayList<>();
            messages.add(user("当前请求"));
            messages.add(toolResponse("tc-0", "read_file", "短结果"));

            CompressionTestSupport.StubChatModel model = new CompressionTestSupport.StubChatModel("摘要");
            ContextPolicy policy = ContextPolicy.builder()
                    .largePayloadTokens(10_000)
                    .build();

            boolean compressed = new CurrentRoundLargeMsgStrategy(new LlmSummarizer(model))
                    .tryCompress(ctx(messages, policy, model,
                            new CompressionTestSupport.RecordingOffloadStore()));

            assertFalse(compressed);
            assertEquals(0, model.calls().size(), "未触发压缩时不应调用 LLM");
        }

        @Test
        @DisplayName("含 tool_calls 的消息被跳过（保持配对）")
        void l5_assistantWithToolCalls_skipped() {
            List<Message> messages = new ArrayList<>();
            messages.add(user("当前请求"));
            messages.add(assistantWithToolCalls("tc-0", "search", ascii(400)));

            CompressionTestSupport.StubChatModel model = new CompressionTestSupport.StubChatModel("摘要");
            ContextPolicy policy = ContextPolicy.builder()
                    .largePayloadTokens(1)
                    .build();

            boolean compressed = new CurrentRoundLargeMsgStrategy(new LlmSummarizer(model))
                    .tryCompress(ctx(messages, policy, model,
                            new CompressionTestSupport.RecordingOffloadStore()));

            assertFalse(compressed, "含 tool_calls 的消息不能被替换，否则 tool 响应变孤儿");
        }

        @Test
        @DisplayName("LLM 失败时不压缩，消息保持原样")
        void l5_llmFails_notCompressed() {
            List<Message> messages = new ArrayList<>();
            messages.add(user("当前请求"));
            messages.add(toolResponse("tc-0", "read_file", ascii(400)));

            CompressionTestSupport.FailingChatModel model = new CompressionTestSupport.FailingChatModel();
            ContextPolicy policy = ContextPolicy.builder()
                    .largePayloadTokens(10)
                    .build();

            boolean compressed = new CurrentRoundLargeMsgStrategy(new LlmSummarizer(model))
                    .tryCompress(ctx(messages, policy, model,
                            new CompressionTestSupport.RecordingOffloadStore()));

            assertFalse(compressed);
            assertEquals(ascii(400),
                    ((ToolResponseMessage) messages.get(1)).getResponses().get(0).responseData(),
                    "降级路径下原文必须完整保留");
        }
    }

    // ==================================================================
    // L6 —— 当前轮整体 LLM 压缩
    // ==================================================================
    @Nested
    @DisplayName("L6 CurrentRoundOverallStrategy")
    class L6CurrentRoundOverall {

        @Test
        @DisplayName("当前轮多条消息被压缩为单条摘要，最近 user 原话保留")
        void l6_currentRound_compressedToSingleSummary() {
            List<Message> messages = new ArrayList<>();
            messages.add(user("当前请求"));
            messages.add(toolResponse("tc-0", "read_file", "结果1"));
            messages.add(assistantWithToolCalls("tc-1", "grep", "{}"));
            messages.add(toolResponse("tc-1", "grep", "结果2"));
            messages.add(assistant("中间结论"));

            CompressionTestSupport.StubChatModel model = new CompressionTestSupport.StubChatModel("整体摘要");
            CompressionTestSupport.RecordingOffloadStore store = new CompressionTestSupport.RecordingOffloadStore();
            ContextPolicy policy = ContextPolicy.builder()
                    .currentRoundRatio(0.3)
                    .build();

            boolean compressed = new CurrentRoundOverallStrategy(new LlmSummarizer(model))
                    .tryCompress(ctx(messages, policy, model, store));

            assertTrue(compressed, "当前轮整体应被压缩");
            assertEquals(2, messages.size(), "当前轮 4 条消息应压缩为 1 条摘要");
            assertEquals("当前请求", textOf(messages.get(0)), "最近 user 原话必须保留");
            assertTrue(textOf(messages.get(1)).startsWith("[当前任务压缩摘要]"),
                    "压缩产物应为当前任务摘要，实际=" + textOf(messages.get(1)));
            assertEquals(1, store.offloadCount(), "当前轮原文应被 offload");
            assertEquals(4, store.original("uuid-1").size(), "offload 的应是当前轮全部消息");
        }

        @Test
        @DisplayName("压缩比为 1.0 时不压缩（目标不小于原值）")
        void l6_ratioOne_notCompressed() {
            List<Message> messages = new ArrayList<>();
            messages.add(user("当前请求"));
            messages.add(assistant("回复"));
            messages.add(assistant("回复2"));

            CompressionTestSupport.StubChatModel model = new CompressionTestSupport.StubChatModel("摘要");
            ContextPolicy policy = ContextPolicy.builder()
                    .currentRoundRatio(1.0)
                    .build();

            boolean compressed = new CurrentRoundOverallStrategy(new LlmSummarizer(model))
                    .tryCompress(ctx(messages, policy, model,
                            new CompressionTestSupport.RecordingOffloadStore()));

            assertFalse(compressed, "目标 token 不小于原值时压缩无意义");
            assertEquals(0, model.calls().size());
        }

        @Test
        @DisplayName("当前轮只有 user 一条时不压缩")
        void l6_onlyUserMessage_notCompressed() {
            List<Message> messages = new ArrayList<>();
            messages.add(user("当前请求"));

            CompressionTestSupport.StubChatModel model = new CompressionTestSupport.StubChatModel("摘要");

            boolean compressed = new CurrentRoundOverallStrategy(new LlmSummarizer(model))
                    .tryCompress(ctx(messages, ContextPolicy.builder().currentRoundRatio(0.3).build(),
                            model, new CompressionTestSupport.RecordingOffloadStore()));

            assertFalse(compressed);
        }

        @Test
        @DisplayName("LLM 失败时不压缩，消息保持原样")
        void l6_llmFails_notCompressed() {
            List<Message> messages = new ArrayList<>();
            messages.add(user("当前请求"));
            messages.add(assistant("回复"));
            messages.add(assistant("回复2"));

            CompressionTestSupport.FailingChatModel model = new CompressionTestSupport.FailingChatModel();

            boolean compressed = new CurrentRoundOverallStrategy(new LlmSummarizer(model))
                    .tryCompress(ctx(messages, ContextPolicy.builder().currentRoundRatio(0.3).build(),
                            model, new CompressionTestSupport.RecordingOffloadStore()));

            assertFalse(compressed);
            assertEquals(3, messages.size());
        }
    }

    // ==================================================================
    // 跨策略通用不变量
    // ==================================================================
    @Test
    @DisplayName("所有 L1-L6 策略在无输入时都返回 false 且不抛异常")
    void allStrategies_emptyInput_returnFalse() {
        List<Message> messages = new ArrayList<>();
        messages.add(user("唯一一条消息"));
        ContextPolicy policy = ContextPolicy.defaults();
        CompressionTestSupport.StubChatModel model = new CompressionTestSupport.StubChatModel("摘要");
        CompressionTestSupport.RecordingOffloadStore store = new CompressionTestSupport.RecordingOffloadStore();

        List<CompressionStrategy> strategies = List.of(
                new HistoricalToolListStrategy(),
                new LargeMsgOffloadWithKeepStrategy(),
                new LargeMsgOffloadNoKeepStrategy(),
                new HistoricalRoundSummaryStrategy(new LlmSummarizer(model)),
                new CurrentRoundLargeMsgStrategy(new LlmSummarizer(model)),
                new CurrentRoundOverallStrategy(new LlmSummarizer(model)));

        for (CompressionStrategy strategy : strategies) {
            assertFalse(strategy.tryCompress(ctx(messages, policy, model, store)),
                    strategy.name() + " 在无可压缩内容时不应返回 true");
        }
        assertEquals(1, messages.size(), "无可压缩内容时消息列表不应被改动");
    }

    @Test
    @DisplayName("TokenEstimator 对超大消息的估算足以支撑 largePayloadTokens 判据")
    void tokenEstimator_supportsLargePayloadThreshold() {
        // 策略用 TokenEstimator.estimateTokens(Message) 与 largePayloadTokens 比较，
        // 该判定必须与列表估算口径一致，否则阈值行为不可预测
        int listEstimate = TokenEstimator.estimateTokens(List.of(user(ascii(400))));
        int singleEstimate = TokenEstimator.estimateTokens(user(ascii(400)));

        assertTrue(singleEstimate > 10,
                "400 个 ASCII 字符的单条估算应远超 10 token，实际=" + singleEstimate);
        assertTrue(listEstimate > singleEstimate,
                "列表估算额外计入每消息固定开销，应更大");
    }
}
