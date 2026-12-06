package com.deepseek.harness.business.controller;

import com.deepseek.harness.business.service.SessionService;
import com.deepseek.harness.business.service.VersionControlService;
import com.deepseek.harness.common.ApiResult;
import com.deepseek.harness.config.AuthFilter;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 对话版本管理 REST API（只读）：查看某工作区在每轮对话前后的文件变更。
 *
 * <p>接口全部是<b>只读</b>：快照的创建（{@code git init} / {@code git commit}）只由后端在对话轮次
 * 边界自行触发（见 {@code ChatStreamService} 与 {@link VersionControlService}），
 * 这里不提供任何「提交 / 回滚 / 改文件」的入口——避免把「看历史」顺手做成「能改用户项目」。
 *
 * <p>路径边界与文件编辑器一致：{@code workspacePath} 由客户端指定，必须是本机已存在的目录，
 * 默认不额外限制（面向「用户主动查看自己选的工作区」），如需收敛可用
 * {@code harness.file-roots}；接口的安全边界由本地访问控制链（令牌 + Host/Origin 白名单 +
 * 默认仅回环监听）承担。
 *
 * <p><b>带 {@code sessionId} 的接口要做归属校验</b>：工作区路径本身没有行归属概念，
 * 但「某个会话的快照」属于具体的人——不校验 sessionId 归属，等于让任何登录用户
 * 换一个 id 就能看到别人会话改过哪些文件。
 */
@RestController
@RequestMapping("/api/v1/version")
@RequiredArgsConstructor
public class VersionController {

    private final VersionControlService versionControlService;

    /** 会话归属校验（{@code sessionId} 来自客户端，必须确认它属于当前登录者）。 */
    private final SessionService sessionService;

    /**
     * 版本管理状态：是否启用、git 是否已安装、该工作区是否已有快照、快照数量与最近一次。
     *
     * <p>前端据此决定展示「请先安装 git」/「还没有快照」/ 正常列表。
     * 该接口<b>不会</b>初始化仓库：只是打开看一眼，不应该在磁盘上创建任何东西。
     */
    @GetMapping("/status")
    public ApiResult<Map<String, Object>> status(@RequestParam String workspacePath) {
        return ApiResult.ok(versionControlService.status(workspacePath));
    }

    /** 快照列表（新的在前）。limit 缺省取配置默认值。 */
    @GetMapping("/commits")
    public ApiResult<Map<String, Object>> commits(
            @RequestParam String workspacePath, @RequestParam(defaultValue = "0") int limit) {
        List<Map<String, Object>> list = versionControlService.commits(workspacePath, limit);
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("workspacePath", workspacePath);
        data.put("commits", list);
        data.put("count", list.size());
        return ApiResult.ok(data);
    }

    /**
     * 某个会话产生过的对话快照（新的在前，已排除基线）。
     *
     * <p>聊天区域用它显示「本轮改动了 N 个文件，点开可看具体变更」：只回传该会话自己的快照，
     * 且每条都带 {@code fileCount}，不需要为每条快照再查一次文件清单。
     *
     * <p>同样是只读：仓库还没建立时返回空列表（前端据此不展示任何提示）。
     */
    @GetMapping("/session-commits")
    public ApiResult<Map<String, Object>> sessionCommits(
            @RequestParam String workspacePath,
            @RequestParam(required = false) Long sessionId,
            @RequestParam(defaultValue = "0") int limit,
            @RequestAttribute(name = AuthFilter.ATTR_USER_ID, required = false) Long userId) {
        // sessionId 由客户端传入，必须校验它属于当前登录者：否则任何登录用户
        // 换一个 sessionId 就能看到别人会话的快照清单（以及后续 file-diff 的文件内容）。
        // sessionId 为空时表示「不按会话过滤」，不涉及他人数据，无需校验。
        if (sessionId != null) {
            sessionService.require(userId, sessionId);
        }
        List<Map<String, Object>> list = versionControlService.commitsBySession(workspacePath, sessionId, limit);
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("workspacePath", workspacePath);
        data.put("sessionId", sessionId);
        data.put("commits", list);
        data.put("count", list.size());
        return ApiResult.ok(data);
    }

    /**
     * 单个快照的变更文件清单（新增 / 修改 / 删除 + 增删行数）。
     *
     * @param base 对比基线（可选）：缺省 = 该快照的父提交（「这一轮改了什么」）；
     *             传另一条快照的哈希 = 与任意历史版本对比；传 {@code worktree} = 与当前工作区对比
     */
    @GetMapping("/commit")
    public ApiResult<Map<String, Object>> commit(
            @RequestParam String workspacePath,
            @RequestParam String hash,
            @RequestParam(required = false) String base) {
        return ApiResult.ok(versionControlService.commitDetail(workspacePath, hash, base));
    }

    /**
     * 某个快照里单个文件的<b>前后全文内容</b>（前端用 diff 组件展示整份文件的变化）。
     *
     * <p>返回 {@code { path, status, before, after, binary, truncated, limit }}；
     * 二进制文件与超长内容会通过 {@code binary} / {@code truncated} 标记出来，
     * 而不是把几 MB 的内容直接塞进响应。
     *
     * @param base 同 {@link #commit} 的 base；传 {@code worktree} 时对比对象是磁盘上的当前文件
     */
    @GetMapping("/file-diff")
    public ApiResult<Map<String, Object>> fileDiff(
            @RequestParam String workspacePath,
            @RequestParam String hash,
            @RequestParam String path,
            @RequestParam(required = false) String base) {
        return ApiResult.ok(versionControlService.fileDiff(workspacePath, hash, path, base));
    }

    /**
     * 回收版本仓库的磁盘空间（{@code reflog expire} + {@code gc --prune=now}）。
     *
     * <p>这是本组接口里<b>唯一有副作用</b>的一个，因此刻意与其它只读接口区分开：
     *
     * <ul>
     *   <li>回收的是本地快照仓库里的不可达对象，<b>不触碰工作区</b>，也不影响用户自己的 git 仓库；
     *   <li>代价是被清掉的历史快照无法再通过 reflog 找回，所以必须由用户显式点击触发，绝不自动执行；
     *   <li>存在的意义：排除规则只对「新文件」生效，历史遗留的依赖/构建产物只能靠 gc 回收。
     * </ul>
     *
     * @return { beforeBytes, afterBytes, freedBytes, commitCount }
     */
    @PostMapping("/gc")
    public ApiResult<Map<String, Object>> gc(@RequestParam String workspacePath) {
        return ApiResult.ok(versionControlService.gc(workspacePath));
    }
}
