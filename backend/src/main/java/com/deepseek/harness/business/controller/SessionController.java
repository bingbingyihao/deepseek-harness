package com.deepseek.harness.business.controller;

import com.deepseek.harness.business.pojo.dto.BindServerDTO;
import com.deepseek.harness.business.pojo.dto.BindWorkspaceDTO;
import com.deepseek.harness.business.pojo.dto.CreateSessionDTO;
import com.deepseek.harness.business.pojo.dto.RenameSessionDTO;
import com.deepseek.harness.business.pojo.dto.SessionPermissionDTO;
import com.deepseek.harness.business.pojo.vo.ItemsVO;
import com.deepseek.harness.business.pojo.vo.SessionVO;
import com.deepseek.harness.business.service.SessionService;
import com.deepseek.harness.common.ApiResult;
import jakarta.validation.Valid;
import java.util.LinkedHashMap;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** 会话 REST API。 */
@RestController
@RequestMapping("/api/v1/sessions")
@RequiredArgsConstructor
@Slf4j
public class SessionController {

    private final SessionService sessionService;

    /** 会话列表（按更新时间倒序，可选的按工作区过滤）。 */
    @GetMapping
    public ApiResult<ItemsVO<SessionVO>> list(@RequestParam(required = false) Long workspaceId) {
        return ApiResult.ok(new ItemsVO<>(sessionService.list(workspaceId)));
    }

    /** 新建会话（path 为工作区文件夹，可选；后端按路径复用/自动创建工作区）。 */
    @PostMapping
    public ApiResult<SessionVO> create(@Valid @RequestBody CreateSessionDTO dto) {
        return ApiResult.ok(sessionService.create(dto.getTitle(), dto.getPath()));
    }

    /**
     * 新建临时会话：不需要用户选文件夹，后端在配置的父目录下按会话 uuid 建独立子目录。
     *
     * <p>父目录取 {@code harness.temp-session-dir}，默认 {@code {数据目录}/temp_dir}。
     * 删除该会话时其目录会被一并清理（判据是路径位于临时父目录内，不会波及用户项目目录）。
     */
    @PostMapping("/temp")
    public ApiResult<SessionVO> createTemp(@RequestBody(required = false) CreateSessionDTO dto) {
        return ApiResult.ok(sessionService.createTemp(dto == null ? null : dto.getTitle()));
    }

    /** 会话详情。 */
    @GetMapping("/{id}")
    public ApiResult<SessionVO> get(@PathVariable Long id) {
        return ApiResult.ok(sessionService.get(id));
    }

    /** 按 uuid 查询会话详情（URL 深链用）。 */
    @GetMapping("/by-uuid/{uuid}")
    public ApiResult<SessionVO> getByUuid(@PathVariable String uuid) {
        return ApiResult.ok(sessionService.getByUuid(uuid));
    }

    /** 为会话绑定工作区文件夹（按路径复用；用于旧数据补绑）。 */
    @PostMapping("/{id}/workspace")
    public ApiResult<SessionVO> bindWorkspace(@PathVariable Long id, @Valid @RequestBody BindWorkspaceDTO dto) {
        return ApiResult.ok(sessionService.bindWorkspace(id, dto.getPath()));
    }

    /**
     * 临时会话转正：把临时目录里的产物复制到指定项目文件夹，并改绑到该文件夹。
     *
     * <p>临时会话的产物本来是可弃的（删会话即清理目录），但用户常在临时会话里做出有价值的东西。
     * 这个方法让它能原地变成项目会话，不必手动拷文件。原临时目录保持不动，
     * 用户确认后再删那个临时会话即可。
     */
    @PostMapping("/{id}/promote")
    public ApiResult<Map<String, Object>> promote(@PathVariable Long id, @Valid @RequestBody BindWorkspaceDTO dto) {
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
    public ApiResult<SessionVO> handoff(@PathVariable Long id) {
        return ApiResult.ok(sessionService.handoff(id));
    }

    /** 重命名会话。 */
    @PatchMapping("/{id}")
    public ApiResult<SessionVO> rename(@PathVariable Long id, @Valid @RequestBody RenameSessionDTO dto) {
        return ApiResult.ok(sessionService.rename(id, dto.getTitle()));
    }

    /** 设置会话级权限覆盖（permission 为空字符串表示清除覆盖、回退到全局配置）。 */
    @PatchMapping("/{id}/permission")
    public ApiResult<SessionVO> setPermission(@PathVariable Long id, @RequestBody SessionPermissionDTO dto) {
        return ApiResult.ok(sessionService.setPermission(id, dto.getPermission()));
    }

    /**
     * 绑定/解绑会话操作的远程服务器（serverId 传 null 表示解绑）。
     *
     * <p>服务器身份由用户在此显式指定，<b>不由模型通过工具参数决定</b>：否则工作区文件里的
     * 恶意指令可诱导模型把命令发往任意一台已配置的机器。
     */
    @PostMapping("/{id}/server")
    public ApiResult<SessionVO> bindServer(@PathVariable Long id, @RequestBody BindServerDTO dto) {
        return ApiResult.ok(sessionService.bindServer(id, dto.getServerId()));
    }

    /** 删除会话及其全部消息。 */
    @DeleteMapping("/{id}")
    public ApiResult<Void> delete(@PathVariable Long id) {
        sessionService.delete(id);
        return ApiResult.ok();
    }
}
