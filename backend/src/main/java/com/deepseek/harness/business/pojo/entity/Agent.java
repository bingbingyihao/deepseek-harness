package com.deepseek.harness.business.pojo.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import java.time.LocalDateTime;
import lombok.Data;

/**
 * 通用 Agent 定义（把一个「受限的通用场景助手」固化成一条可发布的配置）。
 *
 * <h2>与 {@link Skill} 的区别</h2>
 *
 * <p>技能（{@link Skill}）是「给某个人自己的模型加一段指令」，改了就影响该用户的全部对话，
 * 没有「交付给别人用」的概念。Agent 是<b>成品</b>：指定用哪些技能、能给多大权限、默认哪个模型，
 * 然后发布给指定用户使用。使用者能改的只有「选模型 / 新建对话 / 清空记录」，
 * 改不了角色设定与能力边界。
 *
 * <h2>三处硬约束（漏一处就等于没做权限）</h2>
 *
 * <ol>
 *   <li>{@link #permission} 是<b>上限</b>，不是实际值：运行时取
 *       {@code min(agent.permission, 使用者自身权限)}，见 {@code AgentAccessService#effectivePermission}。
 *       发布一个「全部允许」的 Agent 不能把使用者的权限抬高。</li>
 *   <li>{@link #allowedSkills} 里的技能 id 在<b>发布时与运行时各校验一次</b>：
 *       必须属于 Agent 创建者，或属于平台内置（{@code user_id IS NULL}）。
 *       只在保存时校验会被「管理员事后改库」绕过。</li>
 *   <li>{@link #status} 必须是 {@link #STATUS_PUBLISHED} 且 {@code agent_grant} 里有授权行，
 *       两者同时成立才能对话。下架后已有会话转只读（见 {@code AgentChatService}）。</li>
 * </ol>
 */
@Data
@TableName("agent")
public class Agent {

    /** 草稿：可编辑，不能对话。 */
    public static final String STATUS_DRAFT = "draft";
    /** 已发布：授权用户可见可对话。 */
    public static final String STATUS_PUBLISHED = "published";
    /** 已下架：不再对新用户开放，已有会话只读。 */
    public static final String STATUS_ARCHIVED = "archived";

    /** 全部合法状态（写入前白名单校验，避免脏值导致「看着下架了其实还能用」）。 */
    public static final java.util.Set<String> VALID_STATUS =
            java.util.Set.of(STATUS_DRAFT, STATUS_PUBLISHED, STATUS_ARCHIVED);

    @TableId(type = IdType.AUTO)
    private Long id;

    /**
     * 创建人（sys_user.id）。
     *
     * <p>{@code null} 表示历史/系统内置：只有 admin 能维护，
     * 且任何人都不能通过「编辑」把它改成自己的（见 {@code AgentService#require}）。
     */
    private Long userId;

    /**
     * 来源会话 id（{@code chat_session.id}）：从某个会话「转出」的 Agent 会记下它。
     *
     * <p><b>为什么需要这个字段</b>：转出不是一次性的复制动作，两者在语义上是绑定的——
     * Agent 的知识库来自那个会话的产物，README 也是照着那段对话生成的。
     * 若不留这条关联，会出现两种说不通的状态：
     *
     * <ol>
     *   <li>用户删掉源会话，Agent 仍在列表里、知识库还是旧内容，
     *       但他再也找不到「这东西是怎么来的」；</li>
     *   <li>删会话时无法提示「会连带删除这个 Agent」——服务端根本不知道有这个 Agent。</li>
     * </ol>
     *
     * <p><b>为空是正常的</b>：手工新建的 Agent（后台表单创建）没有来源会话。
     * 这类 Agent 不受「删会话连带删 Agent」影响。
     *
     * <p>不加外键：会话是软删除（{@code deleted_at}），外键约束会与软删除语义打架，
     * 且历史数据里可能已经指向被物理清理的会话。由服务层显式处理更可控。
     */
    private Long sourceSessionId;

    /**
     * Agent 主目录（知识库）的绝对路径。
     *
     * <h2>为什么要把它存下来，而不是每次按 id 推导</h2>
     *
     * <p>从会话转出的 Agent，主目录放在<b>该会话工作区下的 agent_workspaces/agent-{id}</b>，
     * 这样「会话产物 → Agent 知识库」的复制天然成立（同一个树里）。
     * 但这样一来，主目录位置就依赖「源会话的工作区」，而工作区是会变的：
     * 源会话被彻底删除后，就再也查不到它原来指向哪个目录了——
     * 那时若还靠反查推导，Agent 的知识库会凭空「消失」（找不到目录）。
     *
     * <p>把最终路径落库，等于把「这个 Agent 的家在哪」固定下来，不受源会话后续变化影响。
     *
     * <p><b>为空是正常的</b>：手工新建的 Agent 没有来源会话，用全局目录
     * （{@code {dataDir}/agent_workspaces/agent-{id}}），此字段为空即表示走全局约定。
     */
    private String workspaceDir;

    /** 名称（对话页顶部与侧栏展示）。 */
    private String name;

    /** 头像字符（emoji）。不用图片资源，省一套静态文件与上传链路。 */
    private String avatar;

    /** 简介：列表里说明「这个 Agent 是干什么的」。 */
    private String description;

    /**
     * 角色提示，作为额外 system 消息注入。
     *
     * <p>注入位置固定在「内置能力清单之后、技能之前」（见 {@code ChatStreamService#prepare}）：
     * 排在技能之前，是为了让「你是什么角色」先于「你有哪些技能要求」，
     * 两者冲突时技能细则更具体、应当优先。
     */
    private String systemPrompt;

    /**
     * 能力<b>上限</b>（合法值见 {@code Permissions}）。
     *
     * <p>默认 {@code 只读}：新建一个 Agent 时最保守的起点。
     * 运行时与使用者自身权限取交集方向（更严的那个），绝不抬高。
     */
    private String permission;

    /**
     * 允许注入的技能 id，JSON 数组（如 {@code [1,3]}）。
     *
     * <p>{@code null} 与空数组都表示<b>不注入任何技能</b>——这是刻意的：
     * 「没配」在这里必须是「没有能力」，不能退化成「全部技能」。
     */
    private String allowedSkills;

    /**
     * 允许的工具名，JSON 数组。
     *
     * <p>语义与 {@link #allowedSkills} 相反：{@code null} = 不额外限制（按权限全量放行），
     * 空数组 = 一个都不给。之所以不同，是因为「工具」是权限体系的自然产物，
     * 大多数 Agent 只想用权限控制；而技能是显式挑选的清单，没说就是没有。
     */
    private String allowedTools;

    /** 默认模型名（对话页可再切换）；空=跟随使用者当前活跃提供商。 */
    private String defaultModel;

    /** 状态，见 {@link #STATUS_DRAFT} 等常量。 */
    private String status;

    private LocalDateTime createdAt;

    private LocalDateTime updatedAt;

    /** 是否可作为对话入口打开（发布态）。 */
    public boolean isPublished() {
        return STATUS_PUBLISHED.equals(status);
    }
}
