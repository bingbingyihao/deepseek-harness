package com.deepseek.harness.business.controller;

import com.deepseek.harness.business.pojo.dto.AgentSaveDTO;
import com.deepseek.harness.business.pojo.entity.Agent;
import com.deepseek.harness.business.pojo.entity.Skill;
import com.deepseek.harness.business.pojo.vo.AgentVO;
import com.deepseek.harness.business.pojo.vo.ItemsVO;
import com.deepseek.harness.business.service.AgentChatService;
import com.deepseek.harness.business.service.AgentService;
import com.deepseek.harness.business.service.SkillService;
import com.deepseek.harness.business.tool.ToolRegistry;
import com.deepseek.harness.common.ApiResult;
import com.deepseek.harness.common.BizException;
import com.deepseek.harness.config.AuthFilter;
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
 * 用户端：<b>我自己的 Agent</b>（创建 / 编辑 / 删除 / 查看可用技能）。
 *
 * <h2>为什么普通用户能创建 Agent</h2>
 *
 * <p>「Agent」在本项目里的产品语义是「把一段配置固化成可以反复使用的助手」。
 * 人人都会想把自己调教好的一个会话沉淀成 Agent，若只有管理员能建，
 * 用户就得排队找人代建——那会把这个功能变成「管理员专用的发布流程」，
 * 而不是「每个人都能收拾自己的工作方式」。
 *
 * <h2>那为什么「发布」仍然只在 admin</h2>
 *
 * <p>这两个动作的风险完全不同：
 *
 * <ul>
 *   <li><b>创建/编辑</b>只影响自己（{@code user_id} 由服务端按登录态写入，改不成别人的）；</li>
 *   <li><b>发布</b>是<b>跨用户授权</b>——把某个 Agent 的使用权交给别人。若放开给普通用户，
 *       任何人都能造一个「全部允许 + 全套技能」的 Agent 授权给自己或同伙，等于绕过整个权限体系。</li>
 * </ul>
 *
 * <p>因此本类<b>刻意不提供</b> publish / archive / grant / revoke 任何入口，
 * 那些都在 {@code AdminAgentController}。这条边界靠「本类没有那些方法」保证，
 * 而不是靠「本类里的方法内部再判断一次是不是 admin」——后者容易在加方法时漏掉。
 *
 * <h2>路径与 admin 的分开</h2>
 *
 * <p>{@code /api/v1/my-agents/**}：前缀本身就是声明「这里只操作自己的」。
 * 不用 {@code /agent-chat/**}：那个前缀是「用别人的 Agent 对话」，语义是使用者视角；
 * 本类是「作者视角」，混在一起会让 {@code AgentChatController} 的权限注释失效。
 */
@RestController
@RequestMapping("/api/v1/my-agents")
@RequiredArgsConstructor
@Slf4j
public class MyAgentController {

    private final AgentService agentService;
    /** 转出 Agent 的编排（建记录 + 复制产物 + AI 补全 README/工具）在它里面。 */
    private final AgentChatService agentChatService;

    /** 转出 Agent 的异步任务跟踪（避免同步请求被 Nginx 60 秒超时打断）。 */
    private final com.deepseek.harness.business.service.AgentTaskTracker taskTracker;

    private final SkillService skillService;

    /** 工具清单来自注册表：内置工具是固定的，读它才能给出「有哪些可选」的准确列表。 */
    private final ToolRegistry toolRegistry;

    /**
     * 我创建的 Agent 列表（含草稿；已下架的也列出，否则下架后就找不到了）。
     *
     * <p>与 {@code /agent-chat/agents} 的区别：那个是「我能对话的」（不含已下架、
     * 但含别人授权给我的）；本方法是「我拥有的」（含已下架、不含别人给的）。
     * 两个视角都需要：一个用来聊天，一个用来管理自己造的东西。
     */
    @GetMapping
    public ApiResult<ItemsVO<AgentVO>> list(
            @RequestAttribute(name = AuthFilter.ATTR_USER_ID, required = false) Long userId) {
        if (userId == null) {
            return ApiResult.ok(new ItemsVO<>(List.of()));
        }
        return ApiResult.ok(new ItemsVO<>(agentService.listMine(userId)));
    }

    /** 我的某个 Agent 详情（含技能明细，供编辑表单回填）。 */
    @GetMapping("/{id}")
    public ApiResult<Map<String, Object>> detail(
            @PathVariable Long id, @RequestAttribute(name = AuthFilter.ATTR_USER_ID, required = false) Long userId) {
        // requireForEdit 同时做归属校验：不是自己的 → 404（不泄漏存在性）
        Agent agent = agentService.requireForEdit(userId, false, id);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("agent", AgentVO.of(agent));
        out.put("status", agent.getStatus());
        // 是否已发布：前端据此区分「自己用」与「已被管理员发布给别人」两种文案
        out.put("published", agent.isPublished());
        return ApiResult.ok(out);
    }

    /** 新建 Agent（草稿态，只有自己能用；要给别人用请让管理员发布）。 */
    @PostMapping
    public ApiResult<AgentVO> create(
            @RequestBody AgentSaveDTO dto,
            @RequestAttribute(name = AuthFilter.ATTR_USER_ID, required = false) Long userId) {
        // create 内部会在 userId == null 时抛 401，这里不必重复判断
        return ApiResult.ok(agentService.create(userId, dto));
    }

    /** 编辑我自己的 Agent。 */
    @PatchMapping("/{id}")
    public ApiResult<AgentVO> update(
            @PathVariable Long id,
            @RequestBody AgentSaveDTO dto,
            @RequestAttribute(name = AuthFilter.ATTR_USER_ID, required = false) Long userId) {
        // isAdmin 固定 false：本类前缀是用户侧，管理员要改别人的请走 /admin/agents
        return ApiResult.ok(agentService.update(userId, false, id, dto));
    }

    /**
     * 删除我自己的 Agent。
     *
     * <p>删掉后它名下的会话还在库里，但打不开（{@code requireUsable} 会 404）——
     * 那些对话是使用者自己的内容，不该被作者的一次删除动作抹掉。
     */
    @DeleteMapping("/{id}")
    public ApiResult<Void> delete(
            @PathVariable Long id, @RequestAttribute(name = AuthFilter.ATTR_USER_ID, required = false) Long userId) {
        agentService.delete(userId, false, id);
        return ApiResult.ok();
    }

    /**
     * 把我的某个会话转成 Agent（草稿态，只有自己能用）。
     *
     * <p>这是「用户自己造 Agent」的主路径：他在会话里聊出了想要的效果，
     * 直接把这个会话沉淀下来，不必再对着空白表单回忆自己用了什么设定。
     *
     * <p>请求体只需要一个可选的 {@code name}：其余（模型、权限）由服务端
     * 从会话与配置里推导（见 {@code AgentService#createFromSession} 的表格）。
     * <b>不接受客户端指定 ownerId</b>——归属永远由登录态决定。
     */
    @PostMapping("/from-session/{sessionId}")
    public ApiResult<java.util.Map<String, Object>> createFromSession(
            @PathVariable Long sessionId,
            @RequestBody(required = false) FromSessionDTO dto,
            @RequestAttribute(name = AuthFilter.ATTR_USER_ID, required = false) Long userId) {
        String name = dto == null ? null : dto.name();
        // 走 enrich 版本：建出 Agent 之后还会
        // ① 把会话产物复制进知识库 ② 让模型生成 README ③ 让模型挑工具。
        // 这三步都是尽力而为，失败不影响 Agent 创建。
        // 改成异步：提交任务后立刻返回任务 id，前端轮询进度。
        //
        // 为什么必须这样：转出要跑两次模型调用（生成 README + 挑工具），最坏接近两分钟。
        // 同步请求会被 Nginx 的 proxy_read_timeout（默认 60s）掐断，
        // 而服务端其实还在跑 —— 用户一重试就造出第二个 Agent。
        String taskId = taskTracker.submit(userId, sessionId, progress -> {
            var vo = agentChatService.createFromSessionEnriched(userId, sessionId, name, progress);
            return new com.deepseek.harness.business.service.AgentTaskTracker.Result(vo.getId(), vo.getName());
        });
        if (taskId == null) {
            throw new BizException(429, "你已有多个 Agent 正在创建，请等它们完成后再试");
        }
        java.util.Map<String, Object> out = new java.util.LinkedHashMap<>();
        out.put("taskId", taskId);
        return ApiResult.ok(out);
    }

    /** 「从会话转 Agent」请求体：只允许指定名称，其余字段一律由服务端推导。 */
    public record FromSessionDTO(String name) {}

    /**
     * 查询转出任务的进度。
     *
     * <p>前端在提交后按固定间隔轮询本接口：status=DONE 时用返回的 agentId 跳转，
     * FAILED 时展示 error。任务不存在（或已过期 10 分钟）返回 404，前端应提示重新发起。
     */
    @GetMapping("/tasks/{taskId}")
    public ApiResult<com.deepseek.harness.business.service.AgentTaskTracker.Task> task(
            @PathVariable String taskId,
            @RequestAttribute(name = AuthFilter.ATTR_USER_ID, required = false) Long userId) {
        var t = taskTracker.get(taskId, userId);
        if (t == null) {
            throw new BizException(404, "任务不存在或已过期，请重新发起");
        }
        return ApiResult.ok(t);
    }

    /**
     * 可挑选的技能清单（新建/编辑 Agent 时的技能选择器）。
     *
     * <p>返回「我的技能 + 平台内置技能（{@code user_id IS NULL}）」：
     * 这是 {@code AgentService#resolveSkills} 认可的可用范围，
     * 因此前端只展示这一批，就能保证「选得到的都能真正注入」。
     *
     * <p>别人的技能不出现：即便手工构造请求把别人的技能 id 塞进来，
     * 运行期也会被 {@code resolveSkills} 丢弃并记 warn（那里是最终防线）。
     */
    @GetMapping("/skills")
    public ApiResult<ItemsVO<Map<String, Object>>> skills(
            @RequestAttribute(name = AuthFilter.ATTR_USER_ID, required = false) Long userId) {
        List<Map<String, Object>> items;
        if (userId == null) {
            items = List.of();
        } else {
            // listEnabled 的语义正是「我的 OR 历史全局」，与 resolveSkills 的可用范围一致
            items = skillService.listEnabled(userId).stream()
                    .map(this::skillCard)
                    .toList();
        }
        return ApiResult.ok(new ItemsVO<>(items));
    }

    /**
     * 可挑选的工具清单（编辑 Agent 时的工具选择器）。
     *
     * <p>为什么需要这个接口：{@code agent.allowed_tools} 存的是工具名的 JSON 数组，
     * 但「有哪些工具名可用」只有 {@link ToolRegistry} 知道。让前端手敲名字的话，
     * 拼错一个字母就是一个<b>静默失效</b>的配置——保存成功、运行期该工具不给模型，
     * 界面上完全看不出来。因此把清单下发，前端做勾选而不是输入。
     *
     * <p>返回按能力类别分组的信息，前端据此给出「只读 / 写操作」的提示：
     * 一个「只读」权限的 Agent 勾了写类工具也没有意义（权限 min 之后仍会被过滤掉），
     * 提前让人看清比保存后困惑好。
     *
     * <p><b>不下发 parameters</b>：那是给模型看的 JSON Schema，体积不小，
     * 而选择器只需要「名字 + 说明 + 类别」。
     */
    @GetMapping("/tools")
    public ApiResult<ItemsVO<Map<String, Object>>> tools() {
        List<Map<String, Object>> items = toolRegistry.names().stream()
                .sorted()
                .map(name -> {
                    var tool = toolRegistry.get(name);
                    Map<String, Object> card = new LinkedHashMap<>();
                    card.put("name", name);
                    card.put("description", tool == null ? null : tool.description());
                    card.put("capability", tool == null ? null : tool.capability());
                    return card;
                })
                .toList();
        return ApiResult.ok(new ItemsVO<>(items));
    }

    /** 技能卡片：只回选择器需要的字段（不回指令正文，减少无关数据）。 */
    private Map<String, Object> skillCard(Skill skill) {
        Map<String, Object> card = new LinkedHashMap<>();
        card.put("id", skill.getId());
        card.put("name", skill.getName());
        card.put("description", skill.getDescription());
        // enabled=0 的技能也列出来：作者可能为某个 Agent 专门关掉全局启用再在这里点名引用
        card.put("enabled", skill.getEnabled());
        return card;
    }
}
