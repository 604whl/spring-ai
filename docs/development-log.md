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

---

## 2026-12-06 · 阶段一收官：core 模块单元测试基线（9 个测试类 / 122 用例）

### 问题

T1.2 之后散点式的单类测试无法证明「基线已建立」。阶段一的验收标准是
**≥ 8 个测试类**且覆盖 `ContextCompactor`、`ToolCallExecutor`、`interrupt` 三个包的关键分支 ——
需要把剩余 T1.x 任务一次性补齐。

### 分析

需要覆盖的高价值分支（按「被破坏后后果的严重度」排序）：

| 分支 | 被破坏后的后果 |
|---|---|
| `executeToolCallsAsync` 的并发收敛 | 消息链不闭合 → 会话状态无法落库 |
| `closeDanglingToolCalls` | assistant 声明了 tool_call 却无 tool 响应 → **下次 LLM 调用直接 400** |
| `resolveResumeToolResult` | HITL 审批语义错乱 → 用户点「同意」但工具没执行 |
| `evictIfNeeded` | 大工具结果撑爆上下文 / 白名单工具被误卸载导致 Agent 读不到文件 |
| `replaceToolParams` | userId 泄漏或工具入参被 LLM 篡改 |
| 暂停/恢复状态机 | 多轮 HITL 场景下会话丢失或工具调用被截断 |

### 方案

新增 8 个测试类，累计 **122 个用例**，全部通过：

| 测试类 | 用例 | 覆盖点 |
|---|---|---|
| `TokenEstimatorTest` | 6 | 估算单调性 / CJK 成本 / 每消息固定开销 |
| `ContextCompactorTest` | 12 | 外层门禁、链终止语义、异常吞没、空输入短路 |
| `CompressionStrategyTest` | 27 | L1-L6 逐层触发条件与产出（L1-L3 不调 LLM，L4-L6 调桩 LLM） |
| `ToolCallExecutorParamTest` | 12 | `sanitizeToolCalls` + `replaceToolParams` |
| `ToolCallExecutorEvictionTest` | 11 | `evictIfNeeded` 卸载阈值 / 预览长度 / 白名单排除 |
| `ToolCallExecutorDanglingTest` | 9 | 链尾 tool call 闭合 |
| `ToolCallExecutorApprovalTest` | 15 | HITL 审批关键词匹配 / `ask_user` 直通 |
| `PauseStateStoreTest` | 21 | `PauseState` 快照 / `InMemory` 与 `Jdbc` 两套存储 / TTL 过期 |
| `ToolCallExecutorTimeoutTest` | 9 | T2.3 超时保护（见下条） |

配套抽出 `CompressionTestSupport`：把「桩 LLM」「记录型 OffloadStore」「消息构造器」
从各测试类中抽出来，保证 L1-L6 能在**不依赖真实模型**的前提下被精确断言。

### 测试

```
mvn -o test -pl spring-ai-agentx-core

Tests run: 122, Failures: 0, Errors: 0, Skipped: 0
BUILD SUCCESS
```

### 过程中踩的坑

1. **Spring AI 1.1 的 `Prompt.getContents()` 返回 `String` 而非 `List`** ——
   最初按旧版写法 `prompt.getContents().stream()` 编译失败，
   改用 `prompt.getInstructions().stream()`（返回 `List<Message>`）通过。
   **教训**：Spring AI 1.1 的 Prompt API 与 1.0 有 breaking change，不能凭记忆写。

2. **`read_file` 被写死在卸载白名单里** —— 最初用 `read_file` 构造大结果测试「应当被卸载」，
   结果它命中 `EVICTION_EXCLUDED_TOOLS` 白名单被跳过。把测试工具名改为 `custom_tool` 后通过。
   **教训**：测试夹具必须避开「被特判」的名字，否则测的是白名单而不是被测逻辑。

3. **`AssistantMessage` 构造器签名变化**（承接 T1.2 的坑）——
   构造带 `toolCalls` 的消息要用 `AssistantMessage.builder()`。

4. **JDK 没有 `AtomicBooleanArray`** —— 实现并发收敛门禁时本能地写了 `AtomicBooleanArray`，
   编译报找不到符号，改用 `AtomicIntegerArray`（0=未结算 / 1=已结算）+ CAS 表达同一语义。

5. **PowerShell 写文件引入 UTF-8 BOM** —— `Set-Content -Encoding UTF8` 在 PS 5.1 下会写入 BOM，
   Java 编译器报 `非法字符: '\ufeff'`。
   修法：`[System.IO.File]::WriteAllText($p, $c, (New-Object System.Text.UTF8Encoding($false)))`。

---

## 2026-12-06 · T2.3 工具执行超时保护（真实代码改动）

### 问题

`ToolCallExecutor.executeToolCallsAsync` 用 `Schedulers.boundedElastic()` 并行执行工具，
**没有任何超时机制**。单个工具卡死（网络挂起、文件锁死、死循环）会导致：

1. 该工具的 Future 永不完成 → `completedCount` 永远达不到 `total`；
2. 主流程等待全部工具收敛 → **Agent 循环永久阻塞**，不返回也不报错；
3. 消息链无法闭合 → 会话状态不落库 → 整个会话丢失。

这是分布式 Agent 最常见的「静默挂起」故障，而且**监控面板上看不出任何异常**（没有 error span，因为根本没有 error 发生）。

### 分析

要修的核心是**保证 ReAct 循环的每一条 tool_call 都必然有对应 tool 响应**，
即使工具本身永远不返回。这个不变量一旦破坏，模型下一次调用就会因为
「assistant 消息里有 tool_calls 但没有 tool 响应」而被 OpenAI 兼容接口拒绝（400）。

设计要点：

- 超时必须是**可配置**的，而不是写死 —— 不同工具（HTTP 调用 vs 本地文件读）的合理超时差异巨大；
- 超时后要写入**占位 `ToolResponse`** 并标记为失败 —— 保持协议不变量；
- 超时结算与真实返回之间存在竞态 —— 同一个工具不能既写超时结果又写真实结果；
- 需要防止**双重 finalize**（超时结算后工具恰好返回）导致消息重复追加。

### 方案

**新增** `ToolExecutionTimeoutException`（自定义异常，携带工具名与超时时长）。

**改造** `ToolCallExecutor.executeToolCallsAsync`：

1. 新增 `toolExecutionTimeoutMillis` 字段 + 重载构造器（保留原构造器，默认值为 0 = 不启用超时，**向后兼容**）；
2. 每个工具提交后调度一个 **watchdog 定时任务**，到点后对该工具做 CAS 结算：
   - 用 `AtomicIntegerArray settled` 做「每工具一个结算位」的 CAS 门禁 —— 只有赢得 CAS 的那一方可以写入结果；
   - 超时方写入占位 `ToolResponse`（内容含工具名与超时时长），`success=false`；
3. 用 `AtomicBoolean finalized` 做**整体 finalize 的双重保护** —— 保证「批量追加消息」只发生一次，
   即使超时结算与真实返回并发到达。

**打通配置链路**：

- `AgentLoopExecutor` 的 builder 新增 `toolExecutionTimeoutMillis` 并透传给 `ToolCallExecutor`；
- `ReactAgent.Builder` 暴露 `.toolExecutionTimeoutMillis(long)`，
  用户可在构建 Agent 时指定，例如 `ReactAgent.builder().toolExecutionTimeoutMillis(30_000)`。

### 测试

新增 `ToolCallExecutorTimeoutTest`（9 用例），用**阻塞工具**（`CountDownLatch` 永不释放）验证：

| 用例 | 验证点 |
|---|---|
| 超时后写入占位响应 | 消息链闭合，`ToolResponse` 内容含超时信息 |
| 超时工具标记为失败 | `success=false` 传入 trace |
| 真实返回先到 | 不触发超时结算，正常路径不受影响 |
| 超时与真实返回竞态 | 只有一个写入者产生结果（不重复追加消息） |
| finalize 只发生一次 | 消息数量不翻倍 |
| 未配置超时时 | 行为与改造前完全一致（向后兼容） |
| 多个工具部分超时 | 快工具正常返回、慢工具走超时，两者都收敛 |

### 测试结果

```
mvn -o test -pl spring-ai-agentx-core -Dtest=ToolCallExecutorTimeoutTest

Tests run: 9, Failures: 0, Errors: 0, Skipped: 0
BUILD SUCCESS
```

### 价值

把一个「静默挂起、无任何错误信号」的故障类型，变成了
「有明确超时异常 + 有占位响应 + 有 trace 记录 + 会话能落库」的**可观测、可恢复**行为。
这也直接支撑简历上「工具执行超时保护（避免单工具卡死导致 Agent 循环阻塞）」的表述。

---

## 2026-12-06 · T2.1 / T2.2 压缩可观测性增强（真实代码改动）

### 问题

线上排查上下文压缩时，最常被问的两个问题，**上游完全答不了**：

1. **「为什么这次上下文没被压缩？」**
   → 门禁未过（消息数/token 都没到阈值）、策略链为空、策略链全部判定跳过 ——
   这三种情况上游只有一行日志，trace 表里**查不到任何记录**，只能靠猜。
2. **「压缩是不是彻底失败了？」**
   → 单个策略抛异常时上游 `log.warn` 后继续下一个；但如果**所有策略都失败**，
   上下文会静默膨胀直到撑爆 token 预算 —— 而上游在这里也只有一行 `log.warn`，
   **没有任何 error 级别的信号**，没有任何告警依据。

更关键的是：上游的 `compact()` 方法返回 `void`，
调用方（`AgentLoopExecutor`）**拿不到任何压缩结果**，无法在 trace 上关联。

### 分析

根本原因是**压缩器的返回值设计缺失**。责任链模式里，「链条跑完了但没触发」是一种正常终态，
但当前实现把这个终态和「成功」混为一谈，导致：

- 调用方无法区分「压缩了」和「没压缩」；
- 无法知道「没压缩」是**合理跳过**还是**异常失败**；
- 无法知道**试过哪些策略、为什么没中**。

要补的是**一条完整的判定链**，而不是零散日志。

### 方案

**新增两个不可变记录类型**（放在 `context/compress/` 包）：

1. `CompactionDecision` —— **单个策略**的判定结果：
   - `strategyName` 策略名（如 `L1-HistoricalToolList`）
   - `outcome` 三态：`SKIPPED`（执行了但不触发，链继续）/ `TRIGGERED`（触发，链终止）/ `FAILED`（抛异常，被吞掉后链继续）
   - `detail` 失败时的异常信息（其余为 null）

2. `CompactionResult` —— **一次压缩尝试**的完整终态：
   - `status`：`TRIGGERED` / `SKIPPED` / `FAILED`
   - `gateReason` 未进入策略链的原因（门禁未过 / 策略链为空）
   - `decisions` 每个策略的判定明细（按执行顺序）
   - `triggeredBy` 触发压缩的策略名
   - `beforeTokens` / `afterTokens` / `beforeMessages` / `afterMessages` 前后对比
   - `durationMs` 耗时
   - 便捷方法：`compressed()`、`allStrategiesFailed()`、`skippedCount()`、`failedCount()`、`toJson()`

**改造** `ContextCompactor.compact(...)`：

- 新增带 `Consumer<CompactionResult> resultSink` 的重载 —— **保持原方法签名不变**（向后兼容），
  调用方可通过回调拿到压缩结果；
- 策略链执行时逐个记录 `CompactionDecision`；
- 全部失败时打 `log.error`（`COMPACT_FAILED`）并列出每个策略的失败原因 ——
  这是**必须告警的异常终态**，不能只 warn；
- 全部跳过时同样产出 `SKIPPED` 终态并带上门禁原因。

**新增 trace 通道**（T2.2 的核心）：

- `TraceManager.traceCompactionSkipped(round, strategy, reason, detailJson, durationMs)`；
- `TraceStore.saveCompactionSkipped(...)` —— 写入一条 `COMPACT` span，`success=0`，
  `error_message` 记录未压缩原因，`input_data` 承载各策略判定明细 JSON；
- 三种未压缩场景分别用 `GATE` / `NO_STRATEGY` / `ALL_SKIPPED` / `ALL_FAILED` 标识，便于 SQL 直接聚合。

**顺带修正** `TraceStore` 的 `JdbcTemplate` 初始化时机：
原先在构造器里 `new JdbcTemplate(dataSource)`，导致
「仅为覆写写库方法做断言」的测试桩被迫提供无用的 DataSource。
改为**延迟初始化**（首次使用时创建），既让测试桩更轻，也让 DataSource 的注入顺序更自由。

### 测试

新增 `CompactionObservabilityTest`（14 用例）：

| 分组 | 验证点 |
|---|---|
| 门禁未过 | `status=SKIPPED`、门禁原因明确、策略链未执行、无判定明细 |
| 触发压缩 | `status=TRIGGERED`、`triggeredBy` 正确、前后 token/消息数记录、链在触发处终止 |
| 全部跳过 | `status=SKIPPED`、`skippedCount` 正确、每个策略都留下 SKIPPED 判定 |
| 全部失败 | `status=FAILED`、`failedCount` 正确、每个策略都带失败原因 |
| 部分失败 | 终态为 `SKIPPED` 而非 `FAILED`（避免误告警） |
| trace 写入 | 门禁未过也写 trace（`GATE`）、全部失败写 trace（`ALL_FAILED`）且带明细、触发压缩**不**写 skipped trace |
| 序列化 | `toJson` 含关键字段、正确转义引号与换行 |

用 `RecordingTraceStore`（继承 `TraceStore` 并覆写写库方法）拦截 trace 落库做断言，
**不引入真实数据库依赖**。

### 测试结果

```
mvn -o test -pl spring-ai-agentx-core -Dtest=CompactionObservabilityTest

Tests run: 14, Failures: 0, Errors: 0, Skipped: 0
BUILD SUCCESS
```

### 价值

「为什么上下文没被压缩」从**不可回答**变成**一条 SQL 就能查出来**。
这正是上游缺失、且改动小、争议低、合并概率高的增强类型 —— 适合作为向上游提 PR 的首选。

---

## 2026-12-06 · 全量回归与 GitHub 仓库

### 问题

阶段一 + 阶段二的三批改动累积后，需要一次全量回归确认没有互相破坏，
并把成果推送到 GitHub 公开仓库（简历需要可访问的链接）。

### 分析

- 全量回归必须跑**整个 reactor**（core / rag / samples 三个模块），
  因为 `TraceStore` 的延迟初始化改动影响了 trace 层的公共构造路径；
- GitHub 推送在本机有**代理问题**：全局 `http.proxy = 127.0.0.1:7897` 但代理进程未运行，
  git 访问 GitHub 会报 `Failed to connect to github.com port 443`；
  解决办法是 `GIT_CONFIG_GLOBAL=NUL` 让 git 忽略全局配置走直连（见 `scripts/git-direct.ps1`）。

### 方案

1. 全量回归：`mvn -o test`（整个 reactor）。
2. 分批提交，保持每个 commit 语义独立（便于向上游提 PR 时逐个 cherry-pick）：
   - `663a80f` — test(core): 阶段一测试基线（113 用例 / 8 个测试类）
   - `6df34a8` — feat(core): 工具执行超时保护（T2.3）
   - `1aee387` — feat(core): 压缩可观测性（T2.1 / T2.2）
3. 推送前先建 GitHub 公开仓库并配置 `origin` remote。

### 测试

```
mvn -o test

[INFO] Tests run: 136, Failures: 0, Errors: 0, Skipped: 0
[INFO] BUILD SUCCESS
```

| 模块 | 结果 |
|---|---|
| spring-ai-agentx-core | ✅ 136 用例全绿（10 个测试类） |
| spring-ai-agentx-rag | ✅ BUILD SUCCESS（无测试） |
| spring-ai-agentx-samples | ✅ BUILD SUCCESS（示例在 `src/main`，`mvn test` 不执行） |

### 遇到的问题

- **创建 GitHub 仓库需要 PAT**：本机未安装 `gh` CLI，环境变量中也没有 `GITHUB_TOKEN`。
  GitHub API 直连正常（`GET /user` 返回 401 = 需要认证），说明网络没问题，纯粹缺凭据。
  解决方案：由用户提供一个具备 `repo` 权限的 PAT，或安装 `gh` 后执行 `gh auth login`。

> **后续（2026-12-08）**：用户提供了仓库地址 [`604whl/spring-ai`](https://github.com/604whl/spring-ai)，
> 配置 `origin` remote 并推送成功。详见下方「GitHub 仓库落地」条目。

---

## 2026-12-08 · T2.4 并行工具结果顺序保证 + 三处并发/语义缺陷修复

### 问题

阶段一的并发测试只验证了「正常完成时顺序正确」，但没有验证**极端并发**下的顺序保证，
也没有覆盖**失败路径**的事件与 Hook 上报。深入审查 `executeToolCallsAsync` 后发现了三处真实缺陷。

### 分析

**缺陷一：结果槽位的跨线程可见性无保证（严重）**

原实现用普通 `ArrayList` 存放结果：

```java
List<List<Message>> results = new ArrayList<>(total);
// 各工具线程并发写入：
results.set(index, collected);
// 收尾线程（赢得 finalized CAS 的那个）读取：
appendResultsInOrder(results, messages);
```

`ArrayList.set` **不是 volatile 写**，也没有 happens-before 关系保证。
工具线程写完 `results.set(index, x)` 后立刻 `completedCount.incrementAndGet()`（volatile 写），
收尾线程通过 `incrementAndGet()` 的返回值建立 happens-before —— 但**这只保证了「该工具的计数递增」可见，
不保证「所有其他工具的 `set` 已可见」**。在 60+ 工具并发、耗时抖动大的场景下，
收尾线程完全可能读到某些槽位仍是 `null` → **该工具的响应整条丢失** →
消息链不闭合 → **下一次 LLM 调用直接 400**。

这是「平时跑得好好的，压测才炸」的典型内存可见性缺陷。

**缺陷二：失败工具不发射 `ToolEnd` 事件**

原逻辑只在 `detail.error == null` 时发射 `ToolEnd`：

```java
if (detail.error == null) {
    sink.tryEmitNext(new AgentStreamEvent.ToolEnd(...));
} else if (detail.error instanceof ToolExecutionTimeoutException) {
    sink.tryEmitNext(new AgentStreamEvent.ToolEnd(...));   // 只补了超时这一种
}
```

工具**普通抛异常**（业务错误、参数错误）时，`error` 字段虽然非 null 但既不是 `null` 也不是
`ToolExecutionTimeoutException` → **`ToolEnd` 永远不发射** → 前端界面一直挂着等待该工具结束。

**缺陷三：失败被当成成功上报给 Hook**

`executeSingleTool` 内部把工具异常捕获后兜底成错误 JSON 并 `return errorResult(...)`，
**异常没有向外传播**。于是外层的 `settle(...)` 收到 `error = null`，
判定为「成功」→ `AfterToolExecutionEvent` 携带 `success = true` 发出。

后果：任何基于该 Hook 的下游能力（阶段输出、审计、成功率统计）**会把失败统计成成功**。
这个错误比前两个更隐蔽 —— 它不会导致故障，只会让监控数据失真。

**附带缺陷：看门狗重排期导致超时点漂移**

超时看门狗在提前醒来时，调用自己重新排期，但重排时用的是**完整的阈值时长**而非剩余时长：

```java
if (remaining > 0) {
    scheduleTimeoutWatchdog(..., toolStart, ...);   // 又等一个完整周期
    return;
}
```

实际超时点会漂移到 **2 倍阈值**，超时保护形同虚设。

### 方案

1. **结果槽位改为 `AtomicReference` 数组** —— `AtomicReference.set` 是 volatile 写、
   `get` 是 volatile 读，跨线程可见性由 JMM 直接保证，不再依赖「恰好建立了 happens-before」。
2. **`ToolExecutionResult` / `ToolExecDetail` 增加 `success` 字段** —— 让成败成为**显式数据**，
   而不是靠「`error` 字段是否为 null」间接推断（后者正是缺陷三的根因）。
3. **失败路径统一发射 `ToolEnd`** —— 成功与失败都发，语义统一：ToolEnd 只表示「该工具已结束」。
4. **`AfterToolExecutionEvent` 的 `success` 如实反映执行结果** —— 无论成败都触发该 Hook，
   `success` 字段携带真实值。
5. **看门狗重排期改为按剩余时间调度** —— 保证实际超时点不漂移。

### 测试

新增 `ToolCallExecutorConcurrencyTest`（8 用例）：

| 用例 | 验证点 |
|---|---|
| `concurrency_resultsAppendedInOriginalOrder` | 首个工具最慢、末个最快，结果仍按原始顺序 |
| `concurrency_manyTools_noLostOrDuplicatedResponse` | 60 个并发工具，无响应丢失、无重复追加 |
| `concurrency_onCompleteFiredExactlyOnce` | 收尾恰好触发一次，消息链不重复 |
| `concurrency_mixedWithTimeout_orderPreserved` | 正常工具 + 超时工具混合，顺序不乱 |
| `concurrency_failedTool_stillEmitsToolEnd` | 失败工具也发 `ToolEnd` |
| `concurrency_failedTool_afterToolHookReportsFailure` | 失败时 Hook 收到 `success=false` |
| `concurrency_successfulTool_afterToolHookReportsSuccess` | 成功时 Hook 收到 `success=true` |

### 测试结果

```
mvn -o test   →  Tests run: 144, Failures: 0, Errors: 0
```

### 价值

这三个缺陷都属于「**不改功能、但改了就显著提升可靠性**」的类型，
且改动只涉及并发与状态表达，不改变任何对外 API 语义 —— 是向上游提 PR 的理想形态。

---

## 2026-12-08 · T2.5 工具重试策略（仅幂等工具）

### 问题

工具执行失败（网络抖动、临时 IO 阻塞、MCP 服务短暂不可用）时，当前实现是**一次性失败**：
错误 JSON 直接进入消息链，LLM 只能看到失败，没有「再试一次」的机会。

对只读工具（读文件、grep、列目录）而言这是**纯粹的损失** —— 一次瞬时抖动就导致整轮推理作废。

但**绝不能无条件重试**：写文件、执行 shell、提交订单这类工具重试会产生
**重复副作用** —— 文件被写两次、命令被执行两次。

### 分析

关键矛盾：**「重试」对两类工具的意义完全相反**。

- 对幂等工具：重试是「多一次机会」，收益为正；
- 对非幂等工具：重试是「多执行一次副作用」，代价为负，且**不可撤销**。

因此框架无从得知某个业务工具是否幂等 —— 这必须由使用者显式声明。
框架能做的是：提供一个**安全的默认**（只重试语义确定的只读工具）+
一个**显式扩展**的入口（用户自己声明业务工具幂等）。

### 方案

**新增** `ToolRetryPolicy`（不可变 + Builder）：

- **幂等名单**：默认只含框架自带的只读工具（`read_file` / `list_files` / `glob_files` /
  `grep` / `context_reload`）。写类工具（`write_file` / `edit_file` / `bash`）**永不在名单里**。
- **退避**：指数退避 `initialBackoff × multiplier^(attempt-1)`，受 `maxBackoff` 上限约束。
- **默认关闭**（`maxRetries = 0`）—— 保持上游行为不变。
- **幂等名单是只读快照** —— 外部无法篡改策略判定结果。

**改造** `ToolCallExecutor.executeSingleTool`：把单次 `callback.call` 改为循环，
按策略决定最大尝试次数（`maxRetries + 1` 次）。非幂等工具的 `maxRetries` 视为 0。
退避等待被中断时立即停止重试（恢复中断标志）。

**配置链路**：`ReactAgent.builder().toolRetryPolicy(...)` → `AgentLoopExecutor` → `ToolCallExecutor`。

### 测试

新增 `ToolRetryPolicyTest`（14 用例），**测试权重刻意偏向「不该重试的场景**：

| 分组 | 验证点 |
|---|---|
| 幂等判定 | 默认名单含只读工具、不含写类工具；未在名单内一律不可重试 |
| 名单覆盖 | `replaceIdempotentTools` 覆盖默认名单；名单为不可变快照 |
| 退避计算 | 指数增长、受上限截断、非法序号返回 0 |
| 实际行为 | 幂等工具失败后重试成功；持续失败重试到上限；**非幂等工具只执行一次**；策略未启用时不重试 |

### 测试结果

```
mvn -o test   →  Tests run: 158, Failures: 0, Errors: 0
```

### 过程中踩的坑

**静态字段初始化顺序** —— `ToolRetryPolicy.DISABLED = builder().build()` 写在
`DEFAULT_IDEMPOTENT_TOOLS` 声明之前，而 `Builder` 构造时读取了该静态字段 →
`DISABLED` 初始化时拿到 `null` → `NullPointerException` + `ExceptionInInitializerError`。

**教训**：Java 静态字段按声明顺序初始化，`build()` 依赖的其他静态常量必须**先声明**。

---

## 2026-12-08 · T2.6 Trace 采样与脱敏

### 问题

上游 `agentx_trace` 表把工具入参、工具结果、LLM 输入输出**原样**写入。这些内容经常包含
**口令、身份证号、API Key、Authorization 头、数据库连接串、邮箱手机号**。

一旦 trace 表被导出、被日志采集、被误分享，这些数据就跟着泄漏了。
而原实现**没有任何脱敏钩子** —— 使用者只能在「不写 trace」（丢审计能力）
和「写全量 trace」（担泄漏风险）之间二选一。

同时 trace 是**全量写入**的：每轮 LLM 调用、每次工具执行都落一条 span，
在高并发下既是**存储成本**问题，也是**写库放大**问题（同步 JDBC 写直接算进用户端到端延迟）。

### 分析

两个问题的解法方向不同：

- **脱敏** 是**逐条数据**的处理 → 必须落在写入路径上；
- **采样** 是**整体取舍** → 但**不能简单地按比例丢弃** ——
  失败的 span 恰恰是最该保留的，它们是排查线上问题的唯一线索。

关键设计决策：**把两者都收敛到 `TraceManager` 这一个出口**。
`TraceManager` 是所有 span 的唯一写库入口（LLM / TOOL / COMPACT 三类都经过它），
在此处实现一次即可全覆盖，且未来新增 span 类型不会漏掉。

### 方案

**新增** `TraceSanitizer`（接口 + `Default` 实现）：

- **键名脱敏** —— JSON 文本中出现 `"password":"xxx"` 时把值替换为掩码。
  键名**大小写不敏感且按子串匹配**（`userPassword` 也命中）。
  覆盖三类：认证凭据（password/token/api_key/authorization/cookie…）、
  个人身份（id_card/phone/email/bank_card…）、支付信息（cvv/pin…）。
- **值侧正则** —— 覆盖无法结构化的纯文本：邮箱、手机号、18 位身份证号、
  Bearer Token、AWS Access Key、JDBC 连接串中的口令、**prose 形式的口令**
  （`password is xxx` / `password=xxx`）。
- **鲁棒性** —— 用正则而非 JSON 解析：trace 的 `input_data` 有时是截断片段或被裁剪的日志，
  JSON 解析会失败，正则对残缺文本更鲁棒。
- **故障安全** —— 脱敏器抛异常时**绝不把原文写回去**，改写 `[sanitize-failed]` 占位符。

**新增** `TraceSamplingPolicy`（不可变 + Builder）：

- 成功 span 按比例采样（`rate`）；
- **失败 span 永不丢弃**（`sampleFailures` 默认 true）；
- 支持按会话强制全量（`alwaysSampleConversation`）—— 灰度、问题复现；
- **默认全量采样** —— 采样是有损的，不能默认开启，否则使用者会突然发现
  「昨天还能查到的 trace 现在查不到了」。

**改造** `TraceManager`：新增 `sanitize(...)` 与 `sample(...)` 两个私有方法，
所有 5 个写库方法（`trace` / `traceError` / `traceTool` / `traceCompaction` /
`traceCompactionSkipped`）统一经过它们。

**配置链路**：`ReactAgent.builder().traceSanitizer(...) / .traceSamplingPolicy(...)`
→ `AgentLoopExecutor` → `SessionPersister` → `TraceManager`。

### 测试

新增 `TraceSamplingAndSanitizationTest`（22 用例）：

| 分组 | 验证点 |
|---|---|
| 键名脱敏 | 口令/API Key/token/authorization 命中；子串与大写形式命中；非敏感字段不受影响 |
| 值侧正则 | 邮箱、手机号、身份证号、Bearer Token、JDBC 连接串口令 |
| 接入 TraceManager | 工具入参/结果、LLM 输入输出落库前均被脱敏；未配置时原文落库；**脱敏故障不泄漏原文** |
| 采样 | 默认全量；rate=0 丢成功留失败；rate=0.5 实际比例接近 0.5；强制全量会话；失败 span 永不被丢弃 |

### 测试结果

```
mvn -o test   →  Tests run: 180, Failures: 0, Errors: 0
```

### 过程中踩的坑

**静态单例的共享可变状态** —— `TraceSamplingPolicy.ALL` 是静态单例，
初版把 `sampledCount` / `skippedCount` 计数器放在策略对象里。
全量回归时该测试失败（`expected: <2> but was: <5>`）——
**计数器被其他测试用例累加了**，因为单例是跨用例共享的。

修法：把计数器移到 `TraceManager`（**每会话一个实例**，天然独占），
`TraceSamplingPolicy` 回归为纯粹的**无状态判定策略**。

**教训**：静态单例里放可变计数器是典型的「测试间互相污染」陷阱。
策略对象应当无状态，状态归属于使用它的、会话级的持有者。

**值侧正则漏了 prose 形式** —— 初版只处理了 JSON 键值形式，
但 LLM 的自然语言输出（`my password is hunter2`）不是 JSON，
且 JDBC 连接串的参数是 `password=rootpw` 形式 —— 两者都被漏掉。
补了一条通用键值正则 `(password|secret|token|...)\s*(is|=|:)\s*...` 才覆盖。

---

## 2026-12-08 · GitHub 仓库落地

### 问题

阶段一 + 阶段二的成果全部在本地，需要一个**公开可访问**的链接作为简历佐证。

### 分析

- 仓库由用户创建：`https://github.com/604whl/spring-ai`（账户 `604whl`）；
- 本机未安装 `gh` CLI，但 Git 凭据管理器中已有 `git:https://github.com` 的凭据（用户 `604whl`），
  因此 `git push` 无需额外 PAT；
- **网络是个坑**：全局 `http.proxy = 127.0.0.1:7897`。
  项目早期该代理进程**未运行**，导致 git 访问 GitHub 失败；
  `scripts/git-direct.ps1` 用 `GIT_CONFIG_GLOBAL=NUL` 让 git 忽略全局配置走直连。
  但本次推送时发现**代理进程已经启动** —— 直连反而失败（`Failed to connect to github.com port 443`），
  去掉 `GIT_CONFIG_GLOBAL=NUL`、走代理后推送成功。
  → **代理的可用性是动态的，不能写死任何一种方案**，两边都要能回退。

### 方案

1. `git remote add origin https://github.com/604whl/spring-ai.git`（保留 `upstream` 指向原作者仓库）；
2. 提交 T2.4 / T2.5 / T2.6 三个 commit；
3. 先推特性分支 `feature/t2-trace-policies`（`main` 是受保护分支，直接推需要显式授权），
   再经授权同步 `main`。

### 测试

```
git ls-remote origin
6ff7cff58a20a1c7f0370db0d5d2c2c68b21237e  HEAD
6ff7cff58a20a1c7f0370db0d5d2c2c68b21237e  refs/heads/feature/t2-trace-policies
6ff7cff58a20a1c7f0370db0d5d2c2c68b21237e  refs/heads/main
```

### 提交清单

| Commit | 类型 | 内容 |
|---|---|---|
| `5e8e46c` | docs | README + 开发日志 + 计划书更新（阶段一/二结果） |
| `752116a` | fix | T2.4 并行结果顺序保证 + 三处并发/语义缺陷修复（8 用例） |
| `e7157c7` | feat | T2.5 幂等工具重试策略（14 用例） |
| `6ff7cff` | feat | T2.6 Trace 采样与脱敏（22 用例） |

**累计：11 个测试类 / 180 个用例全绿，3 个 Maven 模块 BUILD SUCCESS。**



---

## 2026-12-08 · T3.2 沙箱本地模式验证（发现并修复 2 个真实缺陷）

### 问题

沙箱是 Agent 框架里最容易被「看起来能跑」掩盖的一环：Docker 不可用时框架会静默退化为宿主机执行（fail-open），
开发者以为「工具在沙箱里跑」，实际命令已经落在宿主机上。
上游的 `samples/v1_1/SandboxTest` 是一个**需要真实 LLM Key 的 Demo**（不是 JUnit 测试），
无法作为回归基线 —— 需要一个不依赖 Docker、不依赖 LLM Key 的验证层。

### 分析

拆解沙箱链路后发现三层各自都可能失效，且**三层都缺少断言**：

1. **后端层**（`LocalExecutionBackend`）：路径越界拦截、命令工作目录、超时保护；
2. **工具层**（`FileSystemTools` / `BashTool` / `GrepTool`）：能否识别 `ToolContext` 里的
   `ExecutionBackend` 并真正走后端；
3. **生命周期层**（`SandboxManager` / `SandboxHook`）：acquire / release 配对，
   以及严格模式（fail-closed）与默认模式（fail-open）的语义分叉。

写完测试一跑，**16 个用例里挂了 2 个 —— 且都不是测试写错，而是代码有真缺陷**。

### 方案

**缺陷一：`LocalExecutionBackend.executeCommand` 的超时保护完全失效。**

原实现是「先同步读完 stdout/stderr，再 `waitFor(timeout)`」：

```java
String stdout = drain(process.getInputStream());   // ← 阻塞直到进程结束
String stderr = drain(process.getErrorStream());
boolean finished = process.waitFor(timeout, TimeUnit.MILLISECONDS);
```

`drain` 会一直读到流结束。命令卡死时，进程永远不退出 → `drain` 永远不返回 →
**`waitFor` 根本没机会执行** → 超时参数形同虚设，调用方永久阻塞。

修法：**stdout / stderr 必须并发读取**。改为后台读线程消费管道，主线程只管 `waitFor(timeout)`，
超时后强杀进程树。这样管道缓冲区满时不会阻塞写，`waitFor` 也能如期返回。

**缺陷二：超时后只杀直接子进程，孙进程泄漏并占用工作目录句柄。**

`process.destroyForcibly()` 只终止 `cmd.exe` / `sh` 本身，
它拉起的孙进程（`ping` / `sleep` / `npm`）继续存活 ——
在 Windows 上表现为**工作目录被占用无法删除**（测试报 `FileSystemException: 另一个程序正在使用此文件`），
在生产上就是**沙箱工作区句柄泄漏**。

修法：新增 `destroyProcessTree()`，Windows 下先 `taskkill /PID <pid> /T /F` 整树强杀，
失败再退回 `destroyForcibly()`。

### 测试

新增 `spring-ai-agentx-core/src/test/java/com/agentx/ai/core/sandbox/SandboxLocalBackendTest.java`（16 用例）：

| 分组 | 验证点 |
|---|---|
| 后端基本语义 | 声明沙箱 / 工作目录为 workspace / 文件读写往返 / 嵌套目录自动创建 |
| 隔离 | 绝对路径越界被拒且文件未创建 / `..` 相对路径逃逸被拒 |
| 目录与检索 | `listFiles` 标记子目录 / `globFiles` 模式匹配 / `grep` 命中与不命中 |
| 命令执行 | 命令确实在 workspace 内执行（输出含 workspace 路径）/ 超时返回 -1 且耗时贴近阈值 |
| 工具联动 | `FileSystemTools` 走后端 → 文件落在 workspace；无后端 → 回落宿主路径 |
| 生命周期 | `acquire` / `release` 闭环；`SandboxHook` BeforeCall 注入、AfterCall 清空，恰好一次 |
| 语义分叉 | 严格模式失败 → `sandboxFailed=true` 且不注入真实后端（fail-closed）；默认模式 → 允许宿主降级 |

```
mvn -o -pl spring-ai-agentx-core test -Dtest=SandboxLocalBackendTest
→ Tests run: 16, Failures: 0, Errors: 0
```

**修复后单测耗时从 30.5s 降到 1.9s** —— 这本身就是缺陷一的直接证据：
原实现的「超时」路径根本没有真正走过超时。

### 过程中踩的坑

**Spring AI 要求 `ToolContext` 的 map 非空** —— 测「无后端回落宿主路径」时传了 `new ToolContext(Map.of())`，
直接抛 `IllegalArgumentException: ToolContext is required by the method as an argument`。
反编译 `MethodToolCallback.validateToolContextSupport` 确认：只要方法签名里有 `ToolContext` 参数，
context map 为空就拒绝执行。改传一个无关键（`userId`）即可。

**宿主回退用例会污染工作区** —— 初版让回落用例把文件写到相对路径，
结果文件真的落在了 `spring-ai-agentx-core/` 模块目录下（进 git 仓库了）。
改为写 `@TempDir` 下的绝对路径。

---

## 2026-12-08 · T3.3 端到端集成测试（压缩 → 暂停 → 恢复 → 子 Agent 委派）

### 问题

压缩、暂停恢复、子 Agent 委派三条链路此前**各有独立单测**，但**组合起来**时的相互作用从未被验证过。
而真实故障恰恰出在组合处：

- 压缩改写了消息链后，暂停快照里的消息还能对上吗？
- 恢复时 `PendingToolCall` 的 id 还能对上工具响应吗？
- 子 Agent 挂起时，主 Agent 快照里的 `children` 是否齐全？

### 分析

关键约束：**不能依赖真实 LLM Key**，否则这条回归链路无法进 CI。

解法是引入一个**脚本化桩模型**（`ScriptedChatModel`）：按预置队列逐轮返回
「纯文本」或「工具调用」两种形态的响应。它实现 `ChatModel`（含默认 `stream` 实现），
因此**主 ReAct 循环**与**压缩摘要调用**（`LlmSummarizer` 走 `StreamingChatModel` 路径）
都能走通 —— 走的是真实的 `ChatClient → Advisor 链 → ReAct 循环 → 工具执行 → 快照 → 恢复` 全路径，
只是把最外层的网络调用换成了确定性的脚本。

### 方案

新增 `spring-ai-agentx-core/src/test/java/com/agentx/ai/core/agent/internal/AgentEndToEndIntegrationTest.java`（5 用例）：

| 用例 | 链路 | 关键断言 |
|---|---|---|
| `e2e_compression_historyToolSegmentCompressed` | 压缩 | 16 条历史工具消息被 L1 压成摘要；判定结果为 `TRIGGERED`；原文已 offload 可回溯 |
| `e2e_pauseThenResume_closesMessageChain` | 暂停 → 恢复 | 返回 `Paused` 且 reason=`HITL_TOOL_REQUEST`；快照末尾是带 `tool_calls` 的 assistant 消息；暂停时工具**未**执行；批准后工具真实执行一次并闭合消息链 |
| `e2e_pauseRejected_toolNotExecuted` | 暂停 → 拒绝 | 工具执行次数为 0 |
| `e2e_subAgentDelegation_resultFedBackToMaster` | 子 Agent | 主模型 2 轮 / 子模型 2 轮；子 Agent 自己的工具被调用；子 Agent 输出透传回主 Agent |
| `e2e_toolFailure_stillProducesToolResponse` | 工具失败 | 失败工具仍产出响应，Agent 继续下一轮并完成 |

### 测试

```
mvn -o -pl spring-ai-agentx-core test -Dtest=AgentEndToEndIntegrationTest
→ Tests run: 5, Failures: 0, Errors: 0

mvn -o -pl spring-ai-agentx-core test
→ Tests run: 201, Failures: 0, Errors: 0   （原 180 + 新增 21）
```

### 过程中踩的坑

**子 Agent 的文本会透传并计入主 Agent 的最终答案** —— 初版断言最终答案严格等于
「子 Agent 已完成，结果是 4」，实际拿到的是「子 Agent 的答案是 4子 Agent 已完成，结果是 4」。

这是**框架的既定设计**而非缺陷：子 Agent 的 `Text` 事件被打上 `source` 标签转发到父 Sink，
前端需要看到子 Agent 的实时输出；但在非流式的 `callForResult` 路径下，
这些文本会与主 Agent 的最终文本一起被聚合。断言改为「包含」语义。

**子 Agent 的工具不是被主 Agent 调用的** —— 误把子 Agent 自己的工具 `worker`
当成了委派入口。真正的委派工具是 `call_worker`（`SubAgentTool.create` 按
`"call_" + agentName` 命名）。补上子模型自身的工具调用轮，让链路更完整。

---

## 2026-12-08 · 阶段三收口

| 项 | 结果 |
|---|---|
| T3.2 沙箱本地模式验证 | ✅ 16 用例，并修复 2 个真实缺陷（超时保护失效、进程树泄漏） |
| T3.3 端到端集成测试 | ✅ 5 用例（压缩 → 暂停 → 恢复 → 子 Agent 委派），不依赖 LLM Key |
| 全量回归 | ✅ **13 个测试类 / 201 个用例全绿** |

**T3.1（跑通 samples 关键场景）** 仍待补 —— 该项的 5 个场景
（`CompressionLayerTest` / `InterruptResumeSessionTest` / `SubAgentSessionTest` /
`MemoryTest` / `TraceAuditTest`）**全部需要真实 LLM Key 与 MySQL / PgVector**，
且它们位于 `samples/src/main`（是可运行 Demo 而非 JUnit 测试），不进入 `mvn test` 回归链路。
本阶段用 T3.3 的桩模型链路补上了「不依赖 Key 的等价验证能力」。
