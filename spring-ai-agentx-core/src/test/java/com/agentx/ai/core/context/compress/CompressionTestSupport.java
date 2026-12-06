package com.agentx.ai.core.context.compress;

import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import reactor.core.publisher.Flux;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 压缩策略测试的共享支撑类。
 *
 * <p>把「桩 LLM」与「记录型 OffloadStore」从各测试类中抽出来，避免重复，
 * 同时保证 L1-L6 各策略能在<b>不依赖真实模型</b>的前提下被精确断言。</p>
 */
public final class CompressionTestSupport {

    private CompressionTestSupport() {
    }

    // ==================== 桩 LLM ====================

    /**
     * 固定返回指定摘要文本的 {@link ChatModel} 桩。
     *
     * <p>同时实现流式与非流式接口 —— {@link LlmSummarizer} 优先走流式路径
     * （规避非流式 RestClient 读超时），只实现其一会导致测试走到 fallback 分支。</p>
     */
    public static class StubChatModel implements ChatModel {

        private final String summary;
        private final List<String> calls = new ArrayList<>();

        public StubChatModel(String summary) {
            this.summary = summary;
        }

        /** 记录收到的 user prompt，便于断言「摘要时确实带上了待压缩原文」。 */
        public List<String> calls() {
            return calls;
        }

        @Override
        public ChatResponse call(Prompt prompt) {
            String userText = prompt.getInstructions().stream()
                    .filter(m -> m instanceof UserMessage)
                    .map(m -> ((UserMessage) m).getText())
                    .reduce("", (a, b) -> a + b);
            calls.add(userText);
            return new ChatResponse(List.of(new Generation(new AssistantMessage(summary))));
        }

        @Override
        public Flux<ChatResponse> stream(Prompt prompt) {
            return Flux.just(call(prompt));
        }
    }

    /**
     * 总是失败的 {@link ChatModel} 桩 —— 用于验证 LLM 摘要失败时的降级路径。
     */
    public static class FailingChatModel implements ChatModel {

        @Override
        public ChatResponse call(Prompt prompt) {
            throw new IllegalStateException("模拟 LLM 调用失败");
        }

        @Override
        public Flux<ChatResponse> stream(Prompt prompt) {
            return Flux.error(new IllegalStateException("模拟 LLM 调用失败"));
        }
    }

    // ==================== 记录型 OffloadStore ====================

    /**
     * 记录型 {@link OffloadStore}：把 offload 的原文按 uuid 存起来，供断言「原文确实被卸载了」。
     */
    public static class RecordingOffloadStore implements OffloadStore {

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

        /** 已卸载的段数量。 */
        public int offloadCount() {
            return store.size();
        }

        /** 某个 uuid 对应的原文。 */
        public List<Message> original(String uuid) {
            return store.getOrDefault(uuid, List.of());
        }
    }

    // ==================== 消息构造 ====================

    /** 构造一条 user 消息。 */
    public static UserMessage user(String text) {
        return new UserMessage(text);
    }

    /** 构造一条纯文本 assistant 消息。 */
    public static AssistantMessage assistant(String text) {
        return new AssistantMessage(text);
    }

    /** 构造一条 system 消息。 */
    public static SystemMessage system(String text) {
        return new SystemMessage(text);
    }

    /** 构造一条 assistant(tool_calls) 消息。 */
    public static AssistantMessage assistantWithToolCalls(String id, String toolName, String arguments) {
        return AssistantMessage.builder()
                .content("")
                .toolCalls(List.of(new AssistantMessage.ToolCall(id, "function", toolName, arguments)))
                .build();
    }

    /** 构造一条 tool 响应消息。 */
    public static ToolResponseMessage toolResponse(String id, String toolName, String data) {
        return ToolResponseMessage.builder()
                .responses(List.of(new ToolResponseMessage.ToolResponse(id, toolName, data)))
                .build();
    }

    /** 提取消息的纯文本内容。 */
    public static String textOf(Message message) {
        if (message instanceof AssistantMessage am) {
            return am.getText() != null ? am.getText() : "";
        }
        if (message instanceof ToolResponseMessage trm) {
            StringBuilder sb = new StringBuilder();
            for (ToolResponseMessage.ToolResponse resp : trm.getResponses()) {
                sb.append(resp.responseData());
            }
            return sb.toString();
        }
        String text = message.getText();
        return text != null ? text : "";
    }

    /** 重复生成 n 条 user 消息。 */
    public static List<Message> repeatedUsers(int n, String prefix) {
        List<Message> list = new ArrayList<>(n);
        for (int i = 0; i < n; i++) {
            list.add(user(prefix + i));
        }
        return list;
    }

    /**
     * 构造一段「assistant(tool_calls) + tool 响应」交替的工具段，长度为 {@code pairs} 对。
     */
    public static List<Message> toolRun(int pairs, String idPrefix, String payload) {
        List<Message> list = new ArrayList<>(pairs * 2);
        for (int i = 0; i < pairs; i++) {
            String id = idPrefix + i;
            list.add(assistantWithToolCalls(id, "tool_" + i, "{\"i\":" + i + "}"));
            list.add(toolResponse(id, "tool_" + i, payload));
        }
        return list;
    }
}
