package com.deepseek.harness.business.controller;

import com.deepseek.harness.business.pojo.dto.BindServerDTO;
import com.deepseek.harness.business.pojo.dto.BindWorkspaceDTO;
import com.deepseek.harness.business.pojo.dto.CreateSessionDTO;
import com.deepseek.harness.business.pojo.dto.RenameSessionDTO;
import com.deepseek.harness.business.pojo.dto.SessionPermissionDTO;
import com.deepseek.harness.business.pojo.entity.ChatSession;
import com.deepseek.harness.business.pojo.entity.Workspace;
import com.deepseek.harness.business.pojo.vo.ItemsVO;
import com.deepseek.harness.business.pojo.vo.SessionVO;
import com.deepseek.harness.business.service.MessageService;
import com.deepseek.harness.business.service.SessionExportService;
import com.deepseek.harness.business.service.SessionService;
import com.deepseek.harness.business.service.WorkspaceService;
import com.deepseek.harness.common.ApiResult;
import com.deepseek.harness.common.BizException;
import com.deepseek.harness.config.AuthFilter;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.Valid;
import java.io.IOException;
import java.io.OutputStream;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpHeaders;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 会话 REST API（用户端）。
 *
 * <p><b>本控制器的每一个按 id 操作的入口都带归属人校验</b>：会话是用户私有数据，
 * 隔离必须落在「拿到 id 的那一刻」，而不是只在列表查询里过滤——后者看似隔离了，
 * 但任何人只要拿到别人的会话 id（导出链接、历史日志、浏览器地址栏）就能直接读写，
 * 等于没做。
 *
 * <p>校验一律通过 {@code sessionService.require(userId, id)} 完成，
 * 不属于自己时返回 404（不是 403）：403 等于承认「这条存在，只是不给你看」，
 * 可以据此枚举系统里的会话 id。
 */
@RestController
@RequestMapping("/api/v1/sessions")
@RequiredArgsConstructor
@Slf4j
public class SessionController {

    private final SessionService sessionService;
    private final MessageService messageService;
    private final WorkspaceService workspaceService;
    private final SessionExportService sessionExportService;

    /** 会话列表（按更新时间倒序，可选的按工作区过滤；只列当前用户自己的会话）。 */
    @GetMapping
    public ApiResult<ItemsVO<SessionVO>> list(
            @RequestParam(required = false) Long workspaceId,
            @RequestAttribute(name = AuthFilter.ATTR_USER_ID, required = false) Long userId) {
        return ApiResult.ok(new ItemsVO<>(sessionService.list(userId, workspaceId)));
    }

    /** 新建会话（path 为工作区文件夹，可选；后端按路径复用/自动创建工作区）。 */
    @PostMapping
    public ApiResult<SessionVO> create(
            @Valid @RequestBody CreateSessionDTO dto,
            @RequestAttribute(name = AuthFilter.ATTR_USER_ID, required = false) Long userId) {
        return ApiResult.ok(sessionService.create(userId, dto.getTitle(), dto.getPath()));
    }

    /**
     * 新建临时会话：不需要用户选文件夹，后端在配置的父目录下按会话 uuid 建独立子目录。
     *
     * <p>父目录取 {@code harness.temp-session-dir}，默认 {@code {数据目录}/temp_dir}。
     * 删除该会话时其目录会被一并清理（判据是路径位于临时父目录内，不会波及用户项目目录）。
     */
    @PostMapping("/temp")
    public ApiResult<SessionVO> createTemp(
            @RequestBody(required = false) CreateSessionDTO dto,
            @RequestAttribute(name = AuthFilter.ATTR_USER_ID, required = false) Long userId) {
        return ApiResult.ok(sessionService.createTemp(userId, dto == null ? null : dto.getTitle()));
    }

    /** 会话详情（只能看自己的）。 */
    @GetMapping("/{id}")
    public ApiResult<SessionVO> get(
            @PathVariable Long id, @RequestAttribute(name = AuthFilter.ATTR_USER_ID, required = false) Long userId) {
        return ApiResult.ok(sessionService.get(userId, id));
    }

    /** 按 uuid 查询会话详情（URL 深链用；只能看自己的）。 */
    @GetMapping("/by-uuid/{uuid}")
    public ApiResult<SessionVO> getByUuid(
            @PathVariable String uuid,
            @RequestAttribute(name = AuthFilter.ATTR_USER_ID, required = false) Long userId) {
        return ApiResult.ok(sessionService.getByUuid(userId, uuid));
    }

    /** 为会话绑定工作区文件夹（按路径复用；用于旧数据补绑）。 */
    @PostMapping("/{id}/workspace")
    public ApiResult<SessionVO> bindWorkspace(
            @PathVariable Long id,
            @Valid @RequestBody BindWorkspaceDTO dto,
            @RequestAttribute(name = AuthFilter.ATTR_USER_ID, required = false) Long userId) {
        requireManageableSession(userId, id);
        return ApiResult.ok(sessionService.bindWorkspace(id, dto.getPath()));
    }

    /**
     * 管理模式接口的准入校验：<b>会话必须属于当前用户，且不属于任何 Agent</b>。
     *
     * <p>与 {@code MessageController#requireManageableSession} 同一理由，这里只是把
     * 「会话级」的写操作（改绑目录、转正、改名、改权限、删除）也一并挡住。
     * 其中最要紧的是<b>改权限</b>：Agent 会话的权限上限由 Agent 决定，
     * 若允许从本控制器把它改成「全部允许」，Agent 的防线就被绕过了
     * （虽然后端在计算有效权限时仍会与 Agent 上限取 min，但那条兜底不该是唯一的防线）。
     *
     * <p>Agent 会话请走 {@code /api/v1/agent-chat/**}。用 404 保持与其余归属校验一致。
     */
    private void requireManageableSession(Long userId, Long id) {
        ChatSession session = sessionService.require(userId, id);
        if (session.getAgentId() != null) {
            throw new BizException(404, "会话不存在");
        }
    }

    /**
     * 临时会话转正：把临时目录里的产物复制到指定项目文件夹，并改绑到该文件夹。
     *
     * <p>临时会话的产物本来是可弃的（删会话即清理目录），但用户常在临时会话里做出有价值的东西。
     * 这个方法让它能原地变成项目会话，不必手动拷文件。原临时目录保持不动，
     * 用户确认后再删那个临时会话即可。
     */
    @PostMapping("/{id}/promote")
    public ApiResult<Map<String, Object>> promote(
            @PathVariable Long id,
            @Valid @RequestBody BindWorkspaceDTO dto,
            @RequestAttribute(name = AuthFilter.ATTR_USER_ID, required = false) Long userId) {
        requireManageableSession(userId, id);
        SessionService.PromoteResult result = sessionService.promoteTempSession(id, dto.getPath());
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("session", result.session());
        body.put("copied", result.copied());
        body.put("skipped", result.skipped());
        body.put("targetPath", result.targetPath());
        return ApiResult.ok(body);
    }

    /**
     * 导入到新对话继续：把该会话的对话正文复制到新建会话并返回新会话（原会话不变）。
     *
     * <p>用于上下文接近上限时「开新对话接着聊」，替代压缩/截断历史。
     */
    @PostMapping("/{id}/handoff")
    public ApiResult<SessionVO> handoff(
            @PathVariable Long id, @RequestAttribute(name = AuthFilter.ATTR_USER_ID, required = false) Long userId) {
        return ApiResult.ok(sessionService.handoff(userId, id));
    }

    /** 重命名会话。 */
    @PatchMapping("/{id}")
    public ApiResult<SessionVO> rename(
            @PathVariable Long id,
            @Valid @RequestBody RenameSessionDTO dto,
            @RequestAttribute(name = AuthFilter.ATTR_USER_ID, required = false) Long userId) {
        requireManageableSession(userId, id);
        return ApiResult.ok(sessionService.rename(id, dto.getTitle()));
    }

    /** 设置会话级权限覆盖（permission 为空字符串表示清除覆盖、回退到全局配置）。 */
    @PatchMapping("/{id}/permission")
    public ApiResult<SessionVO> setPermission(
            @PathVariable Long id,
            @RequestBody SessionPermissionDTO dto,
            @RequestAttribute(name = AuthFilter.ATTR_USER_ID, required = false) Long userId) {
        requireManageableSession(userId, id);
        return ApiResult.ok(sessionService.setPermission(id, dto.getPermission()));
    }

    /**
     * 绑定/解绑会话操作的远程服务器（serverId 传 null 表示解绑）。
     *
     * <p>服务器身份由用户在此显式指定，<b>不由模型通过工具参数决定</b>：否则工作区文件里的
     * 恶意指令可诱导模型把命令发往任意一台已配置的机器。
     */
    @PostMapping("/{id}/server")
    public ApiResult<SessionVO> bindServer(
            @PathVariable Long id,
            @RequestBody BindServerDTO dto,
            @RequestAttribute(name = AuthFilter.ATTR_USER_ID, required = false) Long userId) {
        requireManageableSession(userId, id);
        return ApiResult.ok(sessionService.bindServer(id, dto.getServerId(), userId));
    }

    /**
     * 「最近删除」列表（软删除的会话，按删除时间倒序；只列当前用户自己的）。
     *
     * <p>单独一个端点而不是给主列表加 {@code ?deleted=true}：两者的默认语义完全相反
     * （一个只看未删除、一个只看已删除），混在一个接口里容易在调用方漏传参数时把
     * 回收站内容当正常会话渲染出来。
     */
    @GetMapping("/deleted")
    public ApiResult<ItemsVO<SessionVO>> listDeleted(
            @RequestAttribute(name = AuthFilter.ATTR_USER_ID, required = false) Long userId) {
        return ApiResult.ok(new ItemsVO<>(sessionService.listDeleted(userId)));
    }

    /** 从「最近删除」恢复一个会话（只能恢复自己的）。 */
    @PostMapping("/{id}/restore")
    public ApiResult<SessionVO> restore(
            @PathVariable Long id, @RequestAttribute(name = AuthFilter.ATTR_USER_ID, required = false) Long userId) {
        // 恢复的是已软删除的会话，require 会把「已删除」当成不存在，
        // 因此这里用 getIncludingDeleted 做归属校验，再交给 restore 执行。
        // 额外拦一道 Agent 会话：它们在 Agent 页删除后由那个页面管理，
        // 从管理模式恢复会得到一个「老页面打不开、Agent 页也不认」的僵尸条目。
        SessionVO view = sessionService.getIncludingDeleted(userId, id);
        if (view.getAgentId() != null) {
            throw new BizException(404, "会话不存在");
        }
        return ApiResult.ok(sessionService.restore(id));
    }

    /**
     * 回收站列表用：批量查这些会话各自转出了哪些 Agent。
     *
     * <p>让用户在回收站里就看见「彻底删除会连它一起删」，而不是点了才知道。
     * 一次性批量查（前端把 id 拼成逗号串）避免 N+1。
     *
     * <p>路由放在 {@code /{id}} 系列之前：Spring 的路径匹配里，
     * 字面量段 {@code deleted} 与变量段 {@code {id}} 会按具体度优先，
     * 但把它写在前面对读代码的人更清楚，也避免将来加正则约束时踩坑。
     */
    @GetMapping("/deleted/linked-agents")
    public ApiResult<java.util.Map<String, Object>> deletedLinkedAgents(
            @RequestParam(name = "ids", required = false) String ids) {
        java.util.List<Long> sessionIds = new java.util.ArrayList<>();
        if (ids != null && !ids.isBlank()) {
            for (String part : ids.split(",")) {
                try {
                    sessionIds.add(Long.parseLong(part.trim()));
                } catch (NumberFormatException ignored) {
                    // 脏值跳过：这是展示用的增强信息，不该因为一个坏 id 让整个列表报错
                }
            }
        }
        java.util.Map<String, Object> out = new java.util.LinkedHashMap<>();
        out.put("map", sessionService.agentsBySessionIds(sessionIds));
        return ApiResult.ok(out);
    }

    /**
     * 彻底删除（不可恢复）：只对已软删除的会话生效。
     *
     * <p>用独立的 {@code /purge} 而不是给 DELETE 加参数：这是两件危险程度完全不同的事，
     * 让它们在 URL 上就分开，读代码和读访问日志时都不会混淆。
     */
    @DeleteMapping("/{id}/purge")
    public ApiResult<java.util.Map<String, Object>> purge(
            @PathVariable Long id, @RequestAttribute(name = AuthFilter.ATTR_USER_ID, required = false) Long userId) {
        // 同上：purge 的对象是已软删除的会话，归属校验走 getIncludingDeleted。
        // Agent 会话同样不归本控制器管理（理由见 restore）。
        SessionVO view = sessionService.getIncludingDeleted(userId, id);
        if (view.getAgentId() != null) {
            throw new BizException(404, "会话不存在");
        }
        // 彻底删除是**不可恢复**的，这里才联动删除「由这个会话转出的 Agent」。
        // 软删除（DELETE /sessions/{id}）刻意不联动：软删除可恢复，
        // 而 Agent 删了回不来，那会让「恢复会话」得到一个残缺状态。
        java.util.List<String> removedAgents = sessionService.purgeCascade(id);
        java.util.Map<String, Object> out = new java.util.LinkedHashMap<>();
        out.put("removedAgents", removedAgents);
        return ApiResult.ok(out);
    }

    /**
     * 导出该会话的对话记录为 markdown（浏览器直接下载）。
     *
     * <p>为什么用 GET 直出而不是先返回 JSON 再让前端拼文件：对话可能很长，
     * 走 JSON 要经历「序列化 → 前端解析 → 再拼字符串」两次全量搬运，
     * 而这里直接写出，浏览器接管下载与进度，前端只需要一个链接。
     *
     * <p>文件名用会话标题（净化后），并按 RFC 5987 走 {@code filename*}：
     * 中文标题在 Content-Disposition 里必须编码，否则老客户端会拿到乱码或解析失败。
     */
    @GetMapping("/{id}/export")
    public void export(
            @PathVariable Long id,
            @RequestAttribute(name = AuthFilter.ATTR_USER_ID, required = false) Long userId,
            HttpServletResponse response)
            throws IOException {
        ChatSession session = sessionService.require(userId, id);
        Workspace workspace = null;
        if (session.getWorkspaceId() != null) {
            // 工作区可能已被删除（历史数据）：导出不该因此失败，路径一栏省略即可
            try {
                workspace = workspaceService.require(session.getWorkspaceId());
            } catch (Exception e) {
                log.debug("会话 {} 的工作区 {} 已不存在，导出时省略路径", id, session.getWorkspaceId());
            }
        }
        String markdown = sessionExportService.toMarkdown(session, workspace, messageService.listRawBySession(id));
        String fileName = sessionExportService.fileName(session);

        response.setStatus(HttpServletResponse.SC_OK);
        // 用 text/markdown 而不是 text/plain：编辑器与浏览器可据此正确识别格式
        response.setContentType("text/markdown;charset=UTF-8");
        response.setHeader(
                HttpHeaders.CONTENT_DISPOSITION,
                "attachment; filename=\"" + asciiFallback(fileName) + "\"; filename*=UTF-8''" + urlEncode(fileName));
        try (OutputStream out = response.getOutputStream()) {
            sessionExportService.write(markdown, out);
        }
        log.info("会话 {} 的对话记录已导出（{} 字符）", id, markdown.length());
    }

    /** 下载文件名的 ASCII 兜底：非 ASCII 字符统一替换为下划线，避免老客户端解析头部失败。 */
    private static String asciiFallback(String name) {
        StringBuilder sb = new StringBuilder(name.length());
        for (char c : name.toCharArray()) {
            sb.append(c >= 0x20 && c < 0x7f && c != '"' && c != '\\' ? c : '_');
        }
        return sb.toString();
    }

    /** 按 RFC 5987 编码下载文件名（中文/空格等走 filename*，保证浏览器拿到正确名字）。 */
    private static String urlEncode(String name) {
        return URLEncoder.encode(name, StandardCharsets.UTF_8).replace("+", "%20");
    }

    /**
     * 删除会话及其全部消息（只能删自己的）。
     *
     * <p><b>会联动删除由它转出的 Agent</b>：Agent 的知识库与 README 都源自这个会话，
     * 两者语义上是绑定的。返回值里带上被连带删除的 Agent 名称，
     * 前端据此提示「已一并删除 Agent「xxx」」——否则用户会发现列表里少了个东西却不知道为什么。
     *
     * <p>删除影响面由 {@code GET /{id}/delete-impact} 先行查询，两处共用同一个判定，
     * 不会出现「提示说会删 2 个，实际删了 3 个」。
     */
    @DeleteMapping("/{id}")
    public ApiResult<java.util.Map<String, Object>> delete(
            @PathVariable Long id, @RequestAttribute(name = AuthFilter.ATTR_USER_ID, required = false) Long userId) {
        requireManageableSession(userId, id);
        java.util.List<String> removedAgents = sessionService.deleteSessionCascade(userId, id);
        java.util.Map<String, Object> out = new java.util.LinkedHashMap<>();
        out.put("removedAgents", removedAgents);
        return ApiResult.ok(out);
    }

    /**
     * 删除前的影响面：这个会话转出了哪些 Agent（会跟着一起删）。
     *
     * <p>单独一个接口而不是塞进会话详情：详情接口在列表里被高频调用，
     * 每次都去查一次 agent 表没必要；而「要不要删」这个判断只在点删除时发生一次。
     */
    @GetMapping("/{id}/delete-impact")
    public ApiResult<java.util.Map<String, Object>> deleteImpact(
            @PathVariable Long id, @RequestAttribute(name = AuthFilter.ATTR_USER_ID, required = false) Long userId) {
        // 注意：这里**不能**用 requireManageableSession。
        // 它的底层是 sessionService.require(userId, id)，而 require 会过滤掉已软删除的会话；
        // 但本接口的调用场景恰恰是「回收站里的会话」——那些必然是软删除的，
        // 用 require 会一律 404（本次修的报错）。
        // 改为 getIncludingDeleted：包含已删除，归属仍校验，Agent 会话仍拒绝。
        SessionVO view = sessionService.getIncludingDeleted(userId, id);
        if (view.getAgentId() != null) {
            throw new BizException(404, "会话不存在");
        }
        java.util.Map<String, Object> out = new java.util.LinkedHashMap<>();
        out.put("agents", sessionService.agentsFromSession(id));
        return ApiResult.ok(out);
    }
}
