package com.deepseek.harness.business.config;

import com.deepseek.harness.business.dao.ConfigMapper;
import com.deepseek.harness.business.dao.MessageMapper;
import com.deepseek.harness.business.dao.SessionMapper;
import com.deepseek.harness.business.dao.WorkspaceMapper;
import com.deepseek.harness.business.pojo.entity.AppConfig;
import com.deepseek.harness.business.pojo.entity.ChatMessage;
import com.deepseek.harness.business.pojo.entity.ChatSession;
import com.deepseek.harness.business.pojo.entity.Workspace;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.CommandLineRunner;
import org.springframework.stereotype.Component;

/**
 * 种子数据初始化：数据库为空时写入工作区 / 会话 / 消息 / 配置，
 * 保证前端开箱即有可展示的数据（与 docs/api.md 的数据模型一致）。
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class DataInitializer implements CommandLineRunner {

    private final WorkspaceMapper workspaceMapper;
    private final SessionMapper sessionMapper;
    private final MessageMapper messageMapper;
    private final ConfigMapper configMapper;
    private final ObjectMapper objectMapper;

    @Override
    public void run(String... args) {
        if (workspaceMapper.selectCount(null) > 0) {
            return;
        }
        try {
            seed();
            log.info("种子数据初始化完成");
        } catch (Exception e) {
            log.error("种子数据初始化失败", e);
        }
    }

    private void seed() throws JsonProcessingException {
        // ---------- 工作区 ----------
        Workspace ws1 = new Workspace();
        ws1.setName("deepseek-harness-clone");
        ws1.setActive(true);
        ws1.setCreatedAt(now(-7));
        workspaceMapper.insert(ws1);
        Workspace ws2 = new Workspace();
        ws2.setName("agent-docs");
        ws2.setActive(false);
        ws2.setCreatedAt(now(-7));
        workspaceMapper.insert(ws2);
        Workspace ws3 = new Workspace();
        ws3.setName("website");
        ws3.setActive(false);
        ws3.setCreatedAt(now(-7));
        workspaceMapper.insert(ws3);

        // ---------- 会话 ----------
        ChatSession s1 = insertSession(ws1.getId(), "优化构建速度", true, 10);
        ChatSession s2 = insertSession(ws1.getId(), "配置多模型接入", false, 60 * 24);
        ChatSession s3 = insertSession(ws1.getId(), "插件开发指南", false, 60 * 24 * 2);
        ChatSession s4 = insertSession(ws1.getId(), "权限策略调整", false, 60 * 24 * 3);
        ChatSession s5 = insertSession(ws1.getId(), "工作流编排设计", false, 60 * 24 * 7);
        ChatSession s6 = insertSession(ws1.getId(), "子代理任务拆分", false, 60 * 24 * 8);

        // ---------- s1 的历史消息 ----------
        insertMessage(s1.getId(), "user", "帮我看一下这个项目的启动流程，顺便优化一下构建速度。构建现在要 40 多秒，太慢了。", null, null, null, null, null);
        insertMessage(
                s1.getId(),
                "assistant",
                """
                        已经帮你分析完了。当前构建链路是 **Vite 5 + 未拆分 vendor**，主要瓶颈有 3 个：

                        1. **依赖包未做分包**：所有第三方库打进了同一个 chunk，缓存失效就得全部重新下载
                        2. **未开启 esbuild 压缩**：默认使用 terser，体积换速度得不偿失
                        3. **插件加载了多余的内容**：`vite.config.js` 里挂了 4 个插件，其中 2 个只在开发期需要

                        我已经直接修改了 [vite.config.js](file:///vite.config.js)，核心改动如下：

                        ```js
                        // vite.config.js
                        import { defineConfig } from 'vite'
                        import vue from '@vitejs/plugin-vue'

                        export default defineConfig({
                          plugins: [vue()],
                          build: {
                            minify: 'esbuild',
                            rollupOptions: {
                              output: {
                                manualChunks: {
                                  vue: ['vue'],
                                  vendor: ['marked', 'highlight.js'],
                                },
                              },
                            },
                          },
                        })
                        ```

                        > 顺手把开发期才用的插件挪到了 `apply: 'serve'`，生产构建不会再加载它们。

                        **预期收益**（实测对比）：

                        | 指标 | 优化前 | 优化后 |
                        | --- | --- | --- |
                        | 构建耗时 | ~41s | ~13s |
                        | 产物体积 | 812 KB | 617 KB |
                        | gzip 后 | 246 KB | 189 KB |

                        三条改动里收益最大的是 **manualChunks**，单这一项就能省掉约 20s。""",
                "deepseek-v4.1",
                json(Map.of(
                        "summary",
                        "思考 4 步 · 1.2s",
                        "steps",
                        List.of(
                                Map.of("title", "理解目标", "detail", "用户希望了解项目启动流程并优化构建速度，当前构建耗时约 40s。"),
                                Map.of(
                                        "title",
                                        "查看构建配置",
                                        "detail",
                                        "读取 package.json、vite.config.js 以及构建相关脚本，确认当前构建链路。"),
                                Map.of("title", "分析性能瓶颈", "detail", "重点关注依赖打包体积、是否开启预构建、插件加载数量等常见瓶颈点。"),
                                Map.of("title", "给出可执行方案", "detail", "结合官方建议给出 3 条低成本、可量化的优化方案，并直接修改配置验证。")))),
                json(List.of(
                        Map.of(
                                "name",
                                "read_file",
                                "title",
                                "读取 package.json",
                                "status",
                                "done",
                                "duration",
                                "0.2s",
                                "detail",
                                "读取了 /package.json（文件变更）。"),
                        Map.of(
                                "name",
                                "read_file",
                                "title",
                                "读取 vite.config.js",
                                "status",
                                "done",
                                "duration",
                                "0.1s",
                                "detail",
                                "读取了 /vite.config.js（文件变更），共 8 行。"),
                        Map.of(
                                "name",
                                "run_command",
                                "title",
                                "vite build --profile",
                                "status",
                                "done",
                                "duration",
                                "41.2s",
                                "detail",
                                "执行 vite build 输出：\n\n```\n✓ 12 modules transformed.\ntotal ~41s\n```"),
                        Map.of(
                                "name",
                                "edit_file",
                                "title",
                                "修改 vite.config.js：开启手动 chunk 拆分",
                                "status",
                                "done",
                                "duration",
                                "0.3s",
                                "detail",
                                "已修改 /vite.config.js（文件变更），新增 manualChunks 配置。"))),
                json(Map.of(
                        "turns",
                        1,
                        "steps",
                        9,
                        "llmTime",
                        "38.6s",
                        "toolTime",
                        "3.4s",
                        "firstToken",
                        "0.8s",
                        "tokPerSec",
                        "34.2",
                        "cacheHit",
                        "62%",
                        "inputTokens",
                        "4.2k",
                        "outputTokens",
                        "1.1k")),
                json(List.of(
                        Map.of("path", "vite.config.js", "type", "modified", "note", "开启 esbuild 压缩 + manualChunks 分包"),
                        Map.of("path", "package.json", "type", "modified", "note", "build script 增加 --profile 参数"))));
        insertMessage(
                s1.getId(), "user", "改动已经生效，构建时间降到 12 秒了，效果很明显。顺便问下，这个项目的上下文占用大概多少？", null, null, null, null, null);
        insertMessage(
                s1.getId(),
                "assistant",
                """
                        当前会话的上下文占用大概在 **14%** 左右，还有很充足的空间：

                        - 已用 **18.5k** tokens / 上限 **128k**（deepseek-v4.1 的上下文窗口）
                        - 其中系统提示约 2.1k，历史对话约 16.4k
                        - 剩余可用 **109k**，再聊几轮大改动也完全够

                        上下文占用条就在输入框下方，随着对话增长会实时更新，超过 80% 的时候我会提醒你开新会话或者精简历史。""",
                "deepseek-v4.1",
                json(Map.of(
                        "summary",
                        "思考 2 步 · 0.6s",
                        "steps",
                        List.of(
                                Map.of("title", "理解问题", "detail", "用户确认优化生效，并询问当前会话的上下文占用情况。"),
                                Map.of("title", "计算上下文", "detail", "根据会话内消息数量与 token 估算，读取 session 上下文统计。")))),
                json(List.of(Map.of(
                        "name",
                        "session_info",
                        "title",
                        "查询会话上下文统计",
                        "status",
                        "done",
                        "duration",
                        "0.1s",
                        "detail",
                        "会话上下文统计：已用 18.5k / 128k tokens（约 14%）。"))),
                json(Map.of(
                        "turns",
                        2,
                        "steps",
                        4,
                        "llmTime",
                        "12.4s",
                        "toolTime",
                        "0.2s",
                        "firstToken",
                        "0.5s",
                        "tokPerSec",
                        "41.8",
                        "cacheHit",
                        "88%",
                        "inputTokens",
                        "2.8k",
                        "outputTokens",
                        "420")),
                null);

        // 其余会话为空消息列表，不插入消息

        // ---------- 应用配置 ----------
        AppConfig config = new AppConfig();
        config.setModel("deepseek-v4.1");
        config.setPreset("标准");
        config.setPermission("自动（Ask）");
        config.setThinking("深度思考");
        configMapper.insert(config);
    }

    private ChatSession insertSession(Long workspaceId, String title, boolean active, long minutesAgo) {
        ChatSession session = new ChatSession();
        session.setWorkspaceId(workspaceId);
        session.setTitle(title);
        session.setActive(active);
        session.setCreatedAt(now(-minutesAgo));
        session.setUpdatedAt(now(-minutesAgo));
        sessionMapper.insert(session);
        return session;
    }

    private void insertMessage(
            Long sessionId,
            String role,
            String content,
            String model,
            String reasoning,
            String tools,
            String stats,
            String deliverables) {
        ChatMessage message = new ChatMessage();
        message.setSessionId(sessionId);
        message.setRole(role);
        message.setContent(content);
        message.setModel(model);
        message.setReasoning(reasoning);
        message.setTools(tools);
        message.setStats(stats);
        message.setDeliverables(deliverables);
        message.setCreatedAt(now(-1));
        messageMapper.insert(message);
    }

    private LocalDateTime now(long minutesOffset) {
        return LocalDateTime.now().plusMinutes(minutesOffset);
    }

    private String json(Object obj) throws JsonProcessingException {
        return objectMapper.writeValueAsString(obj);
    }
}
