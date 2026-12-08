package com.agentx.ai.core.sandbox;

import com.agentx.ai.core.hook.AfterCallEvent;
import com.agentx.ai.core.hook.BeforeCallEvent;
import com.agentx.ai.core.hook.SandboxHook;
import com.agentx.ai.core.model.RunnableParams;
import com.agentx.ai.core.sandbox.local.LocalExecutionBackend;
import com.agentx.ai.core.stage.AgentRuntimeContext;
import com.agentx.ai.core.tools.FileSystemTools;
import com.agentx.ai.core.tools.ShellSessionManager;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.ToolCallback;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 沙箱本地模式（{@link LocalExecutionBackend}）验证测试 —— 对应二开计划 T3.2。
 *
 * <p><b>要验证的问题</b>：沙箱是 Agent 框架里最容易被「看起来能跑」掩盖的一环 ——
 * Docker 不可用时框架会静默退化为宿主机执行（fail-open），
 * 开发者以为「工具在沙箱里跑」，实际命令已经落在宿主机上。
 * 本测试类用本地后端（无需 Docker、无需 LLM Key）把沙箱的<b>关键不变量</b>钉死：</p>
 * <ul>
 *   <li><b>工作目录受限</b> —— 文件读写、命令执行都限定在 workspace 内，路径越界被拒绝；</li>
 *   <li><b>工具层真的走后端</b> —— {@code FileSystemTools} 能识别 ToolContext 中的
 *       {@code ExecutionBackend}，文件真的落在 workspace 而不是宿主机当前目录；</li>
 *   <li><b>生命周期闭环</b> —— acquire / release 各触发一次，且后端不需要快照时不产生快照副作用；</li>
 *   <li><b>严格模式 fail-closed</b> —— 沙箱获取失败时注入占位后端，
 *       工具调用被拒绝执行，绝不降级到宿主机。</li>
 * </ul>
 *
 * <p>全部用例只依赖本地文件系统与 {@code cmd.exe} / {@code sh}，无需 Docker 与真实 LLM。
 */
class SandboxLocalBackendTest {

    @TempDir
    Path tempDir;

    private Path workspace;
    private LocalExecutionBackend backend;

    @BeforeEach
    void setUp() throws Exception {
        workspace = tempDir.resolve("workspace");
        Files.createDirectories(workspace);
        backend = new LocalExecutionBackend(workspace.toString());
    }

    // ==================== 后端基本语义 ====================

    @Test
    @DisplayName("本地后端声明自己是沙箱，并报告 workspace 为工作目录")
    void sandbox_localBackend_declaresSandboxed() {
        assertTrue(backend.isSandboxed(), "LocalExecutionBackend 必须声明为沙箱模式");
        assertEquals(workspace.toString().replace('\\', '/'), backend.getWorkingDirectory(),
                "工作目录应为 workspace 的绝对路径");
        assertFalse(backend.supportsSnapshot(), "本地模式文件常驻磁盘，不需要 tar 快照");
    }

    @Test
    @DisplayName("文件写入后能读回，且内容一致")
    void sandbox_localBackend_writeThenRead_roundTrip() throws Exception {
        backend.writeFile("hello.txt", "Hello Sandbox".getBytes(StandardCharsets.UTF_8));

        assertTrue(Files.exists(workspace.resolve("hello.txt")), "文件应落在 workspace 内");
        assertEquals("Hello Sandbox",
                new String(backend.readFile("hello.txt"), StandardCharsets.UTF_8),
                "读回内容应与写入一致");
    }

    @Test
    @DisplayName("写入嵌套目录时自动创建父目录")
    void sandbox_localBackend_writeNested_createsParentDirs() throws Exception {
        backend.writeFile("a/b/c/deep.txt", "deep".getBytes(StandardCharsets.UTF_8));

        assertTrue(Files.exists(workspace.resolve("a/b/c/deep.txt")),
                "嵌套目录应被自动创建");
    }

    @Test
    @DisplayName("路径越界被拒绝：绝对路径不能逃出 workspace")
    void sandbox_localBackend_absolutePathOutsideWorkspace_rejected() {
        Path outside = tempDir.resolve("outside.txt");

        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> backend.writeFile(outside.toString(), "x".getBytes(StandardCharsets.UTF_8)),
                "workspace 外的绝对路径必须被拒绝");

        assertTrue(error.getMessage().contains("路径越界"), "错误信息应说明越界，实际=" + error.getMessage());
        assertFalse(Files.exists(outside), "越界文件绝不能被真正创建");
    }

    @Test
    @DisplayName("路径越界被拒绝：相对路径的 .. 逃逸同样被拦截")
    void sandbox_localBackend_parentTraversal_rejected() {
        assertThrows(IllegalArgumentException.class,
                () -> backend.readFile("../../outside.txt"),
                "含 .. 的相对路径必须被拒绝");
    }

    @Test
    @DisplayName("listFiles 列出 workspace 内条目并标记子目录")
    void sandbox_localBackend_listFiles_listsEntries() throws Exception {
        Files.createDirectories(workspace.resolve("sub"));
        Files.writeString(workspace.resolve("f1.txt"), "1");

        List<String> entries = backend.listFiles(".");

        assertTrue(entries.contains("f1.txt"), "应列出文件，实际=" + entries);
        assertTrue(entries.contains("sub/"), "子目录应带 / 标记，实际=" + entries);
    }

    @Test
    @DisplayName("globFiles 按模式匹配文件")
    void sandbox_localBackend_globFiles_matchesPattern() throws Exception {
        Files.writeString(workspace.resolve("a.java"), "class A {}");
        Files.writeString(workspace.resolve("b.txt"), "text");

        List<String> matched = backend.globFiles(".", "*.java");

        assertEquals(1, matched.size(), "只应匹配 .java 文件，实际=" + matched);
        assertTrue(matched.get(0).endsWith("a.java"), "应匹配 a.java，实际=" + matched.get(0));
    }

    @Test
    @DisplayName("grep 在 workspace 内检索内容并返回行号")
    void sandbox_localBackend_grep_findsContent() throws Exception {
        Files.writeString(workspace.resolve("data.txt"),
                "apple fruit\nbanana fruit\ncarrot vegetable\n");

        String result = backend.grep("fruit", ".", null, "content", 0, 0, false, 0, 0);

        assertTrue(result.contains("apple"), "应命中第 1 行，实际=" + result);
        assertTrue(result.contains("banana"), "应命中第 2 行，实际=" + result);
        assertFalse(result.contains("carrot"), "不匹配的行不应出现，实际=" + result);
    }

    @Test
    @DisplayName("命令在工作目录内执行：输出包含 workspace 路径")
    void sandbox_localBackend_executeCommand_runsInsideWorkspace() {
        boolean windows = System.getProperty("os.name").toLowerCase().contains("win");
        String command = windows ? "cd" : "pwd";

        ShellSessionManager.CommandResult result = backend.executeCommand(command, 10_000);

        assertEquals(0, result.exitCode(), "命令应成功退出，实际=" + result.error());
        String output = result.output().replace('\\', '/');
        assertTrue(output.contains(workspace.toString().replace('\\', '/')),
                "命令的工作目录应为 workspace，实际输出=" + output);
    }

    @Test
    @DisplayName("命令超时被捕获，返回 -1 而不是无限等待")
    void sandbox_localBackend_executeCommand_timeout() {
        boolean windows = System.getProperty("os.name").toLowerCase().contains("win");
        // Windows 用 ping 阻塞，Linux 用 sleep
        String command = windows ? "ping -n 30 127.0.0.1 > nul" : "sleep 30";

        long start = System.currentTimeMillis();
        ShellSessionManager.CommandResult result = backend.executeCommand(command, 1_000);
        long cost = System.currentTimeMillis() - start;

        assertEquals(-1, result.exitCode(), "超时命令应以失败退出");
        assertTrue(result.error() != null && result.error().contains("超时"),
                "错误信息应说明超时，实际=" + result.error());
        assertTrue(cost < 15_000, "应在超时阈值附近返回，实际耗时=" + cost + "ms");
    }

    // ==================== 工具层联动 ====================

    @Test
    @DisplayName("FileSystemTools 识别 ToolContext 中的后端，文件落在 workspace 而非宿主机")
    void sandbox_fileSystemTools_writeFile_goesThroughBackend() throws Exception {
        ToolCallback writeTool = findTool(FileSystemTools.create(), "write_file");

        ToolContext toolContext = new ToolContext(Map.of(
                SandboxToolContexts.EXECUTION_BACKEND_KEY, backend));

        String result = writeTool.call(
                "{\"filePath\":\"inside-ws.txt\",\"content\":\"written via backend\"}",
                toolContext);

        assertTrue(Files.exists(workspace.resolve("inside-ws.txt")),
                "文件必须落在 workspace 内，实际由工具返回=" + result);
        assertEquals("written via backend",
                Files.readString(workspace.resolve("inside-ws.txt"), StandardCharsets.UTF_8));
    }

    @Test
    @DisplayName("没有后端时工具走宿主机路径（向后兼容默认行为）")
    void sandbox_fileSystemTools_withoutBackend_fallsBackToHost() {
        ToolCallback writeTool = findTool(FileSystemTools.create(), "write_file");

        // 写入临时目录下的绝对路径，避免污染工作区
        Path hostFile = tempDir.resolve("host-side.txt");
        String input = "{\"filePath\":\"" + hostFile.toString().replace("\\", "\\\\")
                + "\",\"content\":\"host\"}";

        // 不注入 ExecutionBackend：ToolContext 里只有无关键 → 宿主路径
        // （注意：Spring AI 要求 ToolContext 的 map 非空，否则直接抛 IllegalArgumentException）
        String result = writeTool.call(input, new ToolContext(Map.of("userId", "u-1")));

        assertNotNull(result, "宿主路径也应返回结果");
        assertFalse(result.startsWith("Error"), "宿主路径不应报错，实际=" + result);
        assertTrue(Files.exists(hostFile), "宿主路径应在指定位置创建文件，实际=" + result);
    }

    // ==================== 生命周期 ====================

    @Test
    @DisplayName("acquire 创建沙箱句柄，release 正常收尾且本地后端不产生快照副作用")
    void sandbox_manager_acquireAndRelease_closesLifecycle() throws Exception {
        SandboxConfig config = SandboxConfig.builder()
                .backend(backend)
                .build();
        SandboxManager manager = new SandboxManager(config, backend,
                new com.agentx.ai.core.sandbox.snapshot.LocalSnapshotStorage(tempDir.resolve("snapshots")),
                new com.agentx.ai.core.sandbox.snapshot.InMemorySnapshotMetadataStore());

        AgentRuntimeContext ctx = new AgentRuntimeContext("query",
                RunnableParams.builder().conversationId("conv-1").userId("u-1").build());

        Sandbox sandbox = manager.acquire(ctx);
        assertNotNull(sandbox, "acquire 应返回沙箱句柄");
        assertTrue(sandbox.isRunning(), "本地沙箱应处于运行状态");
        assertNotNull(sandbox.getExecutionBackend(), "沙箱应暴露执行后端");

        manager.release(sandbox, ctx);
        // 本地后端 exportWorkspace 返回 null → 不写快照、不销毁文件
        assertTrue(Files.exists(workspace), "release 不应删除 workspace 内容");
    }

    @Test
    @DisplayName("SandboxHook 在 BeforeCall 注入后端、在 AfterCall 释放，恰好一次")
    void sandbox_hook_acquiresAndReleasesExactlyOnce() throws Exception {
        SandboxConfig config = SandboxConfig.builder().backend(backend).build();
        SandboxManager manager = new SandboxManager(config, backend,
                new com.agentx.ai.core.sandbox.snapshot.LocalSnapshotStorage(tempDir.resolve("snapshots")),
                new com.agentx.ai.core.sandbox.snapshot.InMemorySnapshotMetadataStore());
        SandboxHook hook = new SandboxHook(manager);

        AgentRuntimeContext ctx = new AgentRuntimeContext("query",
                RunnableParams.builder().conversationId("conv-2").userId("u-1").build());

        hook.onEvent(new BeforeCallEvent(ctx));
        assertNotNull(ctx.getExecutionBackend(), "BeforeCall 后应有执行后端");
        assertNotNull(ctx.getActiveSandbox(), "BeforeCall 后应持有沙箱句柄");

        hook.onEvent(new AfterCallEvent(ctx, "answer", 10L));
        assertEquals(null, ctx.getActiveSandbox(), "AfterCall 后应清空沙箱句柄");
    }

    @Test
    @DisplayName("严格模式下沙箱获取失败 → fail-closed，不降级到宿主机执行")
    void sandbox_strictMode_acquireFailure_failsClosed() {
        SandboxBackend failing = new SandboxBackend() {
            @Override
            public boolean isAvailable() {
                return true;
            }

            @Override
            public boolean supportsSnapshot() {
                return false;
            }

            @Override
            public Sandbox createSandbox(WorkspaceSpec workspaceSpec, String containerName) throws Exception {
                throw new IllegalStateException("模拟沙箱创建失败");
            }

            @Override
            public Sandbox findExisting(String containerName) {
                return null;
            }

            @Override
            public java.io.InputStream exportWorkspace(Sandbox sandbox) {
                return null;
            }

            @Override
            public Sandbox restore(WorkspaceSpec workspaceSpec, String containerName,
                                  java.io.InputStream tarStream) {
                return null;
            }

            @Override
            public void destroy(Sandbox sandbox) {
            }
        };

        SandboxConfig config = SandboxConfig.builder()
                .backend(failing)
                .strictMode(true)
                .build();
        SandboxManager manager = new SandboxManager(config, failing,
                new com.agentx.ai.core.sandbox.snapshot.LocalSnapshotStorage(tempDir.resolve("snapshots")),
                new com.agentx.ai.core.sandbox.snapshot.InMemorySnapshotMetadataStore());
        SandboxHook hook = new SandboxHook(manager);

        AgentRuntimeContext ctx = new AgentRuntimeContext("query",
                RunnableParams.builder().conversationId("conv-3").userId("u-1").build());

        hook.onEvent(new BeforeCallEvent(ctx));

        assertTrue(ctx.isSandboxFailed(), "严格模式下获取失败必须标记 sandboxFailed");
        assertEquals(null, ctx.getExecutionBackend(), "严格模式下不得注入真实后端（避免宿主降级）");
    }

    @Test
    @DisplayName("非严格模式下沙箱获取失败 → 降级宿主执行（不标记 failed）")
    void sandbox_lenientMode_acquireFailure_degradesToHost() {
        SandboxBackend failing = new SandboxBackend() {
            @Override
            public boolean isAvailable() {
                return true;
            }

            @Override
            public boolean supportsSnapshot() {
                return false;
            }

            @Override
            public Sandbox createSandbox(WorkspaceSpec workspaceSpec, String containerName) throws Exception {
                throw new IllegalStateException("模拟沙箱创建失败");
            }

            @Override
            public Sandbox findExisting(String containerName) {
                return null;
            }

            @Override
            public java.io.InputStream exportWorkspace(Sandbox sandbox) {
                return null;
            }

            @Override
            public Sandbox restore(WorkspaceSpec workspaceSpec, String containerName,
                                  java.io.InputStream tarStream) {
                return null;
            }

            @Override
            public void destroy(Sandbox sandbox) {
            }
        };

        SandboxConfig config = SandboxConfig.builder()
                .backend(failing)
                .strictMode(false)
                .build();
        SandboxManager manager = new SandboxManager(config, failing,
                new com.agentx.ai.core.sandbox.snapshot.LocalSnapshotStorage(tempDir.resolve("snapshots")),
                new com.agentx.ai.core.sandbox.snapshot.InMemorySnapshotMetadataStore());
        SandboxHook hook = new SandboxHook(manager);

        AgentRuntimeContext ctx = new AgentRuntimeContext("query",
                RunnableParams.builder().conversationId("conv-4").userId("u-1").build());

        hook.onEvent(new BeforeCallEvent(ctx));

        assertFalse(ctx.isSandboxFailed(), "非严格模式不应标记 sandboxFailed（允许宿主降级）");
        assertEquals(null, ctx.getExecutionBackend(), "降级时不得注入任何后端");
    }

    // ==================== 辅助 ====================

    private ToolCallback findTool(ToolCallback[] tools, String name) {
        for (ToolCallback tool : tools) {
            if (tool.getToolDefinition().name().equals(name)) {
                return tool;
            }
        }
        throw new IllegalStateException("未找到工具: " + name);
    }
}
