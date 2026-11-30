package com.agentx.ai.core.context;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.UserMessage;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link TokenEstimator} 单元测试。
 *
 * <p>覆盖：空输入、中英文混排估算、每消息固定开销、安全系数单调性。</p>
 */
class TokenEstimatorTest {

    @Test
    @DisplayName("null 与空列表返回 0")
    void estimateTokens_emptyInput() {
        assertEquals(0, TokenEstimator.estimateTokens((List<Message>) null));
        assertEquals(0, TokenEstimator.estimateTokens(List.of()));
    }

    @Test
    @DisplayName("null 单条消息返回 0")
    void estimateTokens_nullMessage() {
        assertEquals(0, TokenEstimator.estimateTokens((Message) null));
    }

    @Test
    @DisplayName("估算值随文本长度单调递增")
    void estimateTokens_monotonic() {
        String shortText = "hello";
        String longText = "hello world this is a much longer message body for token estimation";

        int shortTokens = TokenEstimator.estimateTokens(List.of(new UserMessage(shortText)));
        int longTokens = TokenEstimator.estimateTokens(List.of(new UserMessage(longText)));

        assertTrue(longTokens > shortTokens,
                "长文本的估算 token 数应大于短文本：short=" + shortTokens + ", long=" + longTokens);
    }

    @Test
    @DisplayName("中文按 1 字符 ≈ 1 token 估算，明显高于同长度英文")
    void estimateTokens_cjkCostsMoreThanAscii() {
        String text = "内容运营智能体"; // 7 个中文字符
        int cjkTokens = TokenEstimator.estimateTokens(List.of(new UserMessage(text)));

        String ascii = "abcdefg"; // 7 个 ASCII 字符
        int asciiTokens = TokenEstimator.estimateTokens(List.of(new UserMessage(ascii)));

        assertTrue(cjkTokens > asciiTokens,
                "同等字符数下中文估算应更高：cjk=" + cjkTokens + ", ascii=" + asciiTokens);
    }

    @Test
    @DisplayName("每条消息都计入固定开销：同文本 N 条比 1 条多出 (N-1) 个基础开销")
    void estimateTokens_perMessageOverhead() {
        UserMessage msg = new UserMessage("同一段文本");

        int one = TokenEstimator.estimateTokens(List.of(msg));
        int three = TokenEstimator.estimateTokens(List.of(msg, msg, msg));

        // 3 条比 1 条多 2 条消息的开销；开销为固定值 PER_MESSAGE_OVERHEAD，
        // 文本部分完全相同，故差值即 2 * 每消息开销
        int diff = three - one;
        assertTrue(diff >= 8,
                "每条消息应计入固定开销，3 条与 1 条的差值应至少为 2 个开销单位，实际 diff=" + diff);
    }

    @Test
    @DisplayName("不同消息类型（system / user / assistant）都能被估算，不抛异常")
    void estimateTokens_supportsAllMessageTypes() {
        List<Message> messages = new ArrayList<>();
        messages.add(new SystemMessage("你是一个内容运营助手"));
        messages.add(new UserMessage("帮我分析这篇笔记"));
        messages.add(new AssistantMessage("好的，我来分析"));

        int tokens = TokenEstimator.estimateTokens(messages);

        assertTrue(tokens > 0, "多种消息类型混合时应能正常估算，得到正数 token 数");
    }
}
