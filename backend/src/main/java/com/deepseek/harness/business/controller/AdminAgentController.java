package com.deepseek.harness.business.controller;

import com.deepseek.harness.business.pojo.dto.AgentPublishDTO;
import com.deepseek.harness.business.pojo.dto.AgentSaveDTO;
import com.deepseek.harness.business.pojo.entity.Agent;
import com.deepseek.harness.business.pojo.entity.SysUser;
import com.deepseek.harness.business.pojo.vo.AgentVO;
import com.deepseek.harness.business.pojo.vo.ItemsVO;
import com.deepseek.harness.business.service.AgentAccessService;
import com.deepseek.harness.business.service.AgentPublishService;
import com.deepseek.harness.business.service.AgentService;
import com.deepseek.harness.business.service.UserService;
import com.deepseek.harness.common.ApiResult;
import com.deepseek.harness.config.AuthFilter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 后台：Agent 管理（创建 / 编辑 / 发布 / 下架）。
 *
 * <h2>为什么放在 {@code /api/v1/admin/**} 下</h2>
 *
 * <p>「发布」的本质是<b>跨用户授权</b>——把某个 Agent 的使用权交给别人。
 * 这是管理动作，不是普通用户能自助完成的：否则任何登录用户都能造一个
 * 「全部允许 + 全套技能」的 Agent 然后授权给自己，等于绕过权限体系。
 *
 * <p>放在 admin 前缀下的另一个好处是<b>默认受保护</b>：{@link AuthFilter} 对
 * {@code /api/v1/admin/**} 统一要求 admin 角色，因此本类不需要逐个方法写权限注解，
 * 将来新增接口也自动受保护（见 {@code AdminUserController} 的同类说明）。
 *
 * <h2>为什么普通用户也需要一个「我能用哪些 Agent」的入口</h2>
 *
 * <p>那个入口在 {@code AgentChatController}（{@code /api/v1/agent-chat/**}）里，
 * 只需要登录态，不要求 admin。两类接口刻意分开在两个 RequestMapping 前缀下，
 * 避免「同一个类里既有 admin 接口又有用户接口」——那种结构最容易在加方法时
 * 忘记它该归哪一边。
 */
@RestController
@RequestMapping("/api/v1/admin/agents")
@RequiredArgsConstructor
@Slf4j
public class AdminAgentController {

    private final AgentService agentService;
    private final AgentPublishService publishService;
    private final AgentAccessService accessService;
    private final UserService userService;

    /**
     * Agent 列表。
     *
     * <p>{@code scope=mine}（默认）只列自己创建的；{@code scope=all} 列全部（含系统内置与他人创建的）。
     * 两者都允许 admin 调用，区别只是视图——「我创建的」是日常入口，
     * 「全部」是排查「某个 Agent 是谁建的、发布给谁了」时用的。
     */
    @GetMapping
    public ApiResult<ItemsVO<AgentVO>> list(
            @org.springframework.web.bind.annotation.RequestParam(defaultValue = "mine") String scope,
            @RequestAttribute(name = AuthFilter.ATTR_USER_ID, required = false) Long userId) {
        List<AgentVO> items = "all".equalsIgnoreCase(scope) ? agentService.listAll() : agentService.listMine(userId);
        return ApiResult.ok(new ItemsVO<>(items));
    }

    /** Agent 详情（含授权名单，供编辑页展示「已发布给谁」）。 */
    @GetMapping("/{id}")
    public ApiResult<Map<String, Object>> detail(@PathVariable Long id) {
        Agent agent = agentService.require(id);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("agent", AgentVO.of(agent));
        out.put("grantedUserIds", accessService.grantedUserIds(agent.getId()));
        return ApiResult.ok(out);
    }

    /** 新建 Agent（草稿态）。 */
    @PostMapping
    public ApiResult<AgentVO> create(
            @RequestBody AgentSaveDTO dto,
            @RequestAttribute(name = AuthFilter.ATTR_USER_ID, required = false) Long userId) {
        return ApiResult.ok(agentService.create(userId, dto));
    }

    /** 编辑 Agent（只有创建人或 admin）。 */
    @PatchMapping("/{id}")
    public ApiResult<AgentVO> update(
            @PathVariable Long id,
            @RequestBody AgentSaveDTO dto,
            @RequestAttribute(name = AuthFilter.ATTR_USER_ID, required = false) Long userId) {
        // admin 前缀已由 AuthFilter 保证调用者是管理员，这里直接传 true
        return ApiResult.ok(agentService.update(userId, true, id, dto));
    }

    /** 发布并把使用权限授予指定用户（追加或覆盖，见 {@link AgentPublishDTO}）。 */
    @PostMapping("/{id}/publish")
    public ApiResult<AgentVO> publish(
            @PathVariable Long id,
            @RequestBody(required = false) AgentPublishDTO dto,
            @RequestAttribute(name = AuthFilter.ATTR_USER_ID, required = false) Long userId) {
        return ApiResult.ok(publishService.publish(userId, true, id, dto));
    }

    /** 下架（已有会话转只读，授权行保留）。 */
    @PostMapping("/{id}/archive")
    public ApiResult<AgentVO> archive(
            @PathVariable Long id, @RequestAttribute(name = AuthFilter.ATTR_USER_ID, required = false) Long userId) {
        return ApiResult.ok(publishService.archive(userId, true, id));
    }

    /** 退回草稿。 */
    @PostMapping("/{id}/unpublish")
    public ApiResult<AgentVO> unpublish(
            @PathVariable Long id, @RequestAttribute(name = AuthFilter.ATTR_USER_ID, required = false) Long userId) {
        return ApiResult.ok(publishService.unpublish(userId, true, id));
    }

    /** 收回某个用户的使用权限。 */
    @DeleteMapping("/{id}/grants/{userId}")
    public ApiResult<Void> revoke(
            @PathVariable Long id,
            @PathVariable Long userId,
            @RequestAttribute(name = AuthFilter.ATTR_USER_ID, required = false) Long operatorId) {
        publishService.revoke(operatorId, true, id, userId);
        return ApiResult.ok();
    }

    /**
     * 删除 Agent（连同授权行）。
     *
     * <p><b>历史会话不删</b>：那些对话是使用者自己的内容，Agent 被删掉不代表他的记录该消失。
     * 但它们确实再也打不开了——{@code AgentAccessService#requireUsable} 会因
     * 「Agent 不存在」返回 404。
     *
     * <p>这是刻意的取舍：<b>删配置 ≠ 删用户数据</b>。
     * 只想「停止提供服务但保留可查看的历史」，应该用 {@link #archive}（下架）而不是删除。
     */
    @DeleteMapping("/{id}")
    public ApiResult<Void> delete(
            @PathVariable Long id, @RequestAttribute(name = AuthFilter.ATTR_USER_ID, required = false) Long userId) {
        agentService.delete(userId, true, id);
        return ApiResult.ok();
    }

    /**
     * 可授权的用户清单（发布页的「选择操作用户」下拉）。
     *
     * <p>只回 id / 登录名 / 显示名，<b>不回口令摘要与备注</b>——发布页不需要那些，
     * 少下发一个字段就少一处泄漏面（{@code UserService#toVO} 已经做过同样的裁剪，
     * 但这里刻意再取一层，避免将来 toVO 加字段时自动漏到这里）。
     */
    @GetMapping("/grantable-users")
    public ApiResult<ItemsVO<Map<String, Object>>> grantableUsers() {
        // 只取启用状态的账号：停用账号授权了也登不进来，列出来只会让人困惑。
        // 分页拉全量：UserService#page 单页上限 200，而「发布给谁」是全局选择，
        // 少列几个人会让操作者以为「这人不在系统里」。
        List<Map<String, Object>> out = new ArrayList<>();
        long pageNo = 1;
        while (true) {
            Map<String, Object> page = userService.page(null, pageNo, 200);
            Object raw = page.get("items");
            if (!(raw instanceof List<?> rows) || rows.isEmpty()) {
                break;
            }
            for (Object row : rows) {
                if (!(row instanceof Map<?, ?> m)) {
                    continue;
                }
                Object status = m.get("status");
                if (status instanceof Integer s && s == SysUser.STATUS_DISABLED) {
                    continue;
                }
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("id", m.get("id"));
                item.put("username", m.get("username"));
                item.put("displayName", m.get("displayName"));
                out.add(item);
            }
            if (rows.size() < 200) {
                break;
            }
            pageNo++;
            if (pageNo > 50) {
                // 兜底：一万个账号还选不完的话，说明该做搜索而不是继续翻页
                log.warn("可授权用户清单超过 10000 条，已截断");
                break;
            }
        }
        return ApiResult.ok(new ItemsVO<>(out));
    }
}
