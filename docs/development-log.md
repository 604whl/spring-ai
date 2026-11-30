# 二次开发日志（development log）

> 记录每一次改动的「**问题 → 分析 → 方案 → 测试**」四段式。
> 这是面试时最有力的材料：能讲清楚**为什么改、怎么改、怎么验证**，比罗列改了多少行更有说服力。

---

## 2026-11-30 · 基线落地与环境验证

### 问题

需要把上游 `bigchuidw3/spring-ai-agentx`（Apache-2.0）落地为本地二次开发工作区，作为简历第二个项目「源码实践与二次开发」的证据基础。

### 分析

1. **网络受限**：`git` 全局代理配置为 `127.0.0.1:7897`，但该代理进程未运行，导致 `git clone` 直接失败
   （`Failed to connect to github.com port 443 via 127.0.0.1`）。
2. **本地已有素材**：`F:\projectAI\spring-ai-agentx.zip`（18.7 MB）与 `F:\projectAI\agentx-extract-final\spring-ai-agentx-main`
   包含**完整的上游源码**（217 个 Java 文件），但对应的 `.git` 目录**无任何 commit 与 object**
   —— 是以 ZIP 方式落地的，不是真正的 git clone。
3. **Maven 可用**：`maven.aliyun.com` 镜像可达，依赖与 surefire provider 均能正常下载。

### 方案

1. 以 `agentx-extract-final/spring-ai-agentx-main` 为源，完整复制到 `F:\projectAI\spring-ai-agentx-practice`
   （`Copy-Item -Recurse -Force`，217 个 Java 文件校验一致）。
2. `git init -b main` 建立独立仓库，把上游代码作为**基线快照**提交（commit `daaf78f`），
   并配置 `upstream` remote 指向原作者仓库 —— 后续个人的所有改动都以「基线 + 增量」形式 diff，
   便于向上游提 PR 时区分「哪些是我改的」。
3. 离线验证全量构建：`mvn -o -DskipTests clean install` → **BUILD SUCCESS**（3 个 Maven 模块全部通过）。
4. 补 `.gitattributes` 统一 LF 换行。

### 测试

| 项 | 结果 |
|---|---|
| `mvn -o -DskipTests clean compile` | ✅ BUILD SUCCESS |
| `mvn -o -DskipTests clean install` | ✅ BUILD SUCCESS（core / rag / samples） |
| `git ls-files --eol` | ✅ `i/lf w/lf`（换行已归一化） |

### 附带发现

- `spring-ai-agentx-core` 的 124 个 Java 文件**没有任何单元测试**（`src/test` 目录不存在），
  而 6 层压缩策略、并行工具执行、暂停恢复状态机都属于高复杂度逻辑 —— 这是最有价值的切入点。
- 40 个 `*Test` 命名的示例类实际位于 `spring-ai-agentx-samples/src/main`，是**可运行 Demo 而非 JUnit 测试**，
  `mvn test` 不会执行它们。这一点在撰写简历时必须说准，不能把「40 个示例」说成「40 个测试」。

### 为什么加 `.gitattributes`

Windows 开发 + Linux CI 的经典坑：提交时 CRLF 被带入仓库，在 Linux 上构建或解析时出现 `\r` 残留。
这与 XhsAgent 生产部署时踩过的 6 类故障根因中「systemd 单元 CRLF 转义」同源 ——
**同样的坑不应该踩第二次**，故在项目开始就锁死换行符策略。

---

## 2026-11-30 · T1.2 TokenEstimatorTest（core 模块首个测试类）

### 问题

`TokenEstimator` 是上下文压缩的**触发判据** —— 它估算的 token 数决定压缩是否被触发。
估算逻辑偏保守（英文 3 字符/token、中文 1 字符/token、1.2 安全系数、每消息 4 token 固定开销），
但**零测试覆盖**。一旦估算有偏差，会导致压缩「该触发没触发」把上下文撑爆，
或「不该触发却触发」导致无谓的信息损失。

### 分析

关键不变量：
- 估算值必须 **≥ 实际值**（宁可早点压缩，不要等超了再压缩）—— 这是类注释明确声明的设计意图
- 空输入必须返回 0，不能抛 NPE
- 相同文本的多次估算必须**稳定**（无随机性、无隐藏状态）
- 中文与同长度 ASCII 相比，估算应更高

### 方案

新增 `spring-ai-agentx-core/src/test/java/com/agentx/ai/core/context/TokenEstimatorTest.java`，
6 个用例覆盖：

| 用例 | 验证点 |
|---|---|
| `estimateTokens_emptyInput` | `null` 列表 / 空列表 → 0 |
| `estimateTokens_nullMessage` | `null` 单条消息 → 0 |
| `estimateTokens_monotonic` | 文本更长 → 估算 token 数严格更大 |
| `estimateTokens_cjkCostsMoreThanAscii` | 同为 7 字符，中文估算 > ASCII 估算 |
| `estimateTokens_perMessageOverhead` | 3 条消息比 1 条多出 ≥ 2 个固定开销单位 |
| `estimateTokens_supportsAllMessageTypes` | system / user / assistant 三种消息混合不抛异常且估算为正 |

### 测试

```
mvn test -pl spring-ai-agentx-core -Dtest=TokenEstimatorTest

Tests run: 6, Failures: 0, Errors: 0, Skipped: 0, Time elapsed: 0.134 s
BUILD SUCCESS
```

### 过程中踩的坑

1. **`AssistantMessage` 构造器签名不匹配**：最初写成 `new AssistantMessage("...", Map.of())`，
   但 Spring AI 1.1.0 的构造器是 `(String)` 或
   `(String, Map<String,Object>, List<ToolCall>, List<Media>)` —— 两参数版本不存在。
   改为 `new AssistantMessage("好的，我来分析")` 后通过。
   **教训**：Spring AI 的 Message 构造器在 1.1.x 改过，引用旧版本写法会编译失败。

2. **`mvn -o`（离线）跑不了测试**：首次执行报
   `The following artifacts could not be resolved: org.apache.maven.surefire:surefire-junit-platform:jar:3.5.4`。
   原因是 **surefire 的 JUnit Platform provider 未在本地仓库缓存**（编译依赖都在，只有 provider 缺失）。
   去掉 `-o` 联网执行一次后自动下载成功，此后即可离线。
   **教训**：Maven 离线模式要求**连 provider 插件也要预热**，不能只想当然认为「依赖都在就能离线跑测试」。

### 下一步

按计划推进 **T1.5**（`sanitizeToolCalls` 非法 JSON 修复）与 **T1.4**（`replaceToolParams` 参数白名单注入），
两者都在 `ToolCallExecutor` 内，改动小、价值高，且直接对应简历上「工具参数校验与异常隔离」的表述。
