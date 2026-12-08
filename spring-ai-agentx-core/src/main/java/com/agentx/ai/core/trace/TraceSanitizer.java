package com.agentx.ai.core.trace;

import java.util.LinkedHashSet;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Trace 数据脱敏器。
 *
 * <p><b>要解决的问题</b>：trace 表把工具入参、工具结果、LLM 输入输出<b>原样</b>写入
 * {@code agentx_trace}。这些内容经常包含敏感数据 —— 用户口令、身份证号、
 * API Key、Authorization 头、数据库连接串、邮箱手机号。
 * 一旦 trace 表被导出、被日志采集、被误分享，这些数据就跟着泄漏了。</p>
 *
 * <p><b>上游缺失的能力</b>：原实现没有任何脱敏钩子，脱敏完全依赖使用者在
 * 「不写 trace」和「写全量 trace」之间二选一 —— 前者丢审计能力，后者担泄漏风险。</p>
 *
 * <p><b>本类的设计</b>：</p>
 * <ul>
 *   <li><b>键名脱敏</b> —— JSON 文本中出现 {@code "password":"xxx"} 这类键值对时，
 *       把值替换为掩码。这是最主要的泄漏来源，处理成本低、覆盖度高；</li>
 *   <li><b>正则脱敏</b> —— 对无法结构化的纯文本（如工具返回的日志、HTML），
 *       用正则匹配邮箱、手机号、身份证号、Token 等模式并替换；</li>
 *   <li><b>完全可插拔</b> —— 业务有特殊规则时实现 {@link TraceSanitizer} 接口即可替换。</li>
 * </ul>
 *
 * <p><b>默认不脱敏</b>（{@link #DISABLED}）：脱敏会改变审计数据的原文，
 * 影响「还原现场」能力。是否开启、屏蔽哪些字段，应由使用者在知情后决定。</p>
 *
 * @author agentx-practice
 */
public interface TraceSanitizer {

    /** 不脱敏（默认）。 */
    TraceSanitizer DISABLED = new TraceSanitizer() {
        @Override
        public String sanitize(String value) {
            return value;
        }

        @Override
        public boolean enabled() {
            return false;
        }
    };

    /**
     * 脱敏一段文本。返回脱敏后的文本；入参为 null 时返回 null。
     */
    String sanitize(String value);

    /**
     * 是否启用脱敏。未启用时 {@link #sanitize(String)} 应原样返回。
     */
    default boolean enabled() {
        return true;
    }

    /**
     * 基于键名 + 正则的默认脱敏实现。
     *
     * <p>键名匹配是大小写不敏感的：{@code password} / {@code PASSWORD} / {@code userPassword} 都能命中。</p>
     */
    class Default implements TraceSanitizer {

        /** 命中即脱敏的键名（小写比较）。 */
        private final Set<String> sensitiveKeys;

        /** 额外用于值侧匹配的正则。 */
        private final Set<Pattern> valuePatterns;

        /** 掩码文本。 */
        private final String mask;

        public Default() {
            this(defaultSensitiveKeys(), defaultValuePatterns(), "***");
        }

        public Default(Set<String> sensitiveKeys, Set<Pattern> valuePatterns, String mask) {
            this.sensitiveKeys = Set.copyOf(sensitiveKeys);
            this.valuePatterns = Set.copyOf(valuePatterns);
            this.mask = mask;
        }

        /**
         * 默认敏感键名集合。
         *
         * <p>覆盖认证凭据、个人身份信息、支付信息三类。</p>
         */
        public static Set<String> defaultSensitiveKeys() {
            Set<String> keys = new LinkedHashSet<>();
            // 认证凭据
            keys.add("password");
            keys.add("passwd");
            keys.add("pwd");
            keys.add("secret");
            keys.add("token");
            keys.add("access_token");
            keys.add("accesstoken");
            keys.add("refresh_token");
            keys.add("id_token");
            keys.add("api_key");
            keys.add("apikey");
            keys.add("api_secret");
            keys.add("authorization");
            keys.add("auth");
            keys.add("credential");
            keys.add("credentials");
            keys.add("private_key");
            keys.add("client_secret");
            keys.add("session_id");
            keys.add("cookie");
            // 个人身份信息
            keys.add("id_card");
            keys.add("idcard");
            keys.add("id_number");
            keys.add("identity");
            keys.add("passport");
            keys.add("ssn");
            keys.add("phone");
            keys.add("mobile");
            keys.add("telephone");
            keys.add("email");
            keys.add("bank_card");
            keys.add("bankcard");
            keys.add("credit_card");
            keys.add("card_no");
            // 支付信息
            keys.add("cvv");
            keys.add("pin");
            return keys;
        }

        /**
         * 默认值侧正则集合。
         */
        public static Set<Pattern> defaultValuePatterns() {
            Set<Pattern> patterns = new LinkedHashSet<>();
            // 键值形式的口令/凭据（覆盖 prose 写法）：password=xxx / password is xxx / token:xxx
            patterns.add(Pattern.compile(
                    "(?i)(password|passwd|pwd|secret|api[_-]?key|access[_-]?token|client[_-]?secret)"
                            + "\\s*(?:is|=|:)\\s*\"?'?([^\\s\"',}\\]]+)"));
            // 邮箱
            patterns.add(Pattern.compile("[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\\.[A-Za-z]{2,}"));
            // 中国大陆手机号
            patterns.add(Pattern.compile("(?<!\\d)1[3-9]\\d{9}(?!\\d)"));
            // 18 位身份证号（末位可能是 X）
            patterns.add(Pattern.compile("(?<![0-9Xx])\\d{17}[0-9Xx](?![0-9Xx])"));
            // Bearer Token
            patterns.add(Pattern.compile("(?i)Bearer\\s+[A-Za-z0-9._~+/=-]{8,}"));
            // AWS Access Key
            patterns.add(Pattern.compile("(?i)AKIA[0-9A-Z]{16}"));
            // 数据库连接串中的账号密码部分：jdbc:mysql://user:pass@host
            patterns.add(Pattern.compile("(?i)(jdbc:[a-z0-9]+://[^:/\\s]+:)([^@\\s]+)(@)"));
            return patterns;
        }

        @Override
        public String sanitize(String value) {
            if (value == null || value.isEmpty()) {
                return value;
            }
            String result = maskSensitiveKeys(value);
            result = maskValuePatterns(result);
            return result;
        }

        /**
         * 把 JSON 文本中敏感键对应的值替换为掩码。
         *
         * <p>用正则而非 JSON 解析：trace 的 input_data 有时不是合法 JSON
         * （截断的片段、被裁剪的日志），解析会失败；正则对残缺文本更鲁棒。</p>
         */
        private String maskSensitiveKeys(String text) {
            StringBuilder sb = new StringBuilder(text.length());
            Matcher m = Pattern.compile("\"([^\"\\\\]{1,64})\"\\s*:\\s*(\"(?:\\\\.|[^\"\\\\])*\"|[^,}\\s]*)")
                    .matcher(text);
            int last = 0;
            while (m.find()) {
                String key = m.group(1);
                String rawValue = m.group(2);
                if (!isSensitiveKey(key)) {
                    continue;
                }
                sb.append(text, last, m.start());
                sb.append('"').append(key).append("\": \"").append(mask).append('"');
                last = m.end();
            }
            if (last == 0) {
                return text;
            }
            sb.append(text, last, text.length());
            return sb.toString();
        }

        /**
         * 键名是否敏感。子串包含即可命中 —— {@code userPassword} 也算敏感。
         */
        private boolean isSensitiveKey(String key) {
            if (key == null) {
                return false;
            }
            String lower = key.toLowerCase();
            for (String sensitive : sensitiveKeys) {
                if (lower.contains(sensitive)) {
                    return true;
                }
            }
            return false;
        }

        /**
         * 用值侧正则替换敏感内容。
         */
        private String maskValuePatterns(String text) {
            String result = text;
            for (Pattern pattern : valuePatterns) {
                result = pattern.matcher(result).replaceAll(mask);
            }
            return result;
        }
    }
}
