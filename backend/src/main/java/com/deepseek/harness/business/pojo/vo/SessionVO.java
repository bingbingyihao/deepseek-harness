package com.deepseek.harness.business.pojo.vo;

import java.time.LocalDateTime;
import lombok.AllArgsConstructor;
import lombok.Data;

/** 会话视图对象：time 为相对时间的展示文本（如「10 分钟前」）。 */
@Data
@AllArgsConstructor
public class SessionVO {

    private Long id;

    private String uuid;

    private String title;

    /**
     * 归属人 id（sys_user.id）；null 表示升级前的历史无主会话。
     *
     * <p>下发给前端只为让后台能显示「这条会话属于谁」。用户端拿到的永远是自己那批，
     * 因此这个字段在用户端恒定等于当前登录人，前端不需要据此做任何判断。
     *
     * <p>用 setter 补而不是塞进全参构造：本类已有两处固定参数个数的构造被多处调用，
     * 每加一个字段就改一次构造签名，代价与风险都大于收益（见下方 {@code deleted} 的同类说明）。
     */
    private Long userId;

    /** 会话级权限覆盖；为空表示跟随全局配置（仅 ChatStreamService 判断时作全局回退）。 */
    private String permission;

    /** 所属工作区 id（按路径复用；会话无工作区时为 null）。 */
    private Long workspaceId;

    /**
     * 工作区根目录（绝对路径）；没有工作区或工作区未绑定目录时为 null。
     *
     * <p>为什么单独回一个路径：工作区<b>列表</b>会排除项目群的角色沙箱（否则侧栏每建一个群
     * 就多出十几个同名空分组），但前端判断「当前会话有没有工作目录」不能依赖列表——
     * 否则角色会话会被误判成「未绑定工作区」，界面退回「选择文件夹」引导。
     */
    private String workspacePath;

    /**
     * 绑定的远程服务器 id；null 表示未绑定（此时 ssh_* 工具拒绝执行）。
     *
     * <p>仅回 id 与名称，<b>不回任何主机/账号/密码信息</b>：前端只需要展示「当前操作哪台机器」。
     */
    private Long serverId;

    /** 绑定的服务器展示名（便于前端直接渲染；服务器被删时为 null）。 */
    private String serverName;

    private String time;

    private LocalDateTime updatedAt;

    /**
     * 该会话此刻是否有后台生成任务在跑。
     *
     * <p>侧栏靠它在会话项上点一个呼吸小圆点：切换会话不会中断后端生成，
     * 若列表里不体现，用户切走之后完全不知道哪个会话还在干活，只能逐个点回去看。
     * 数据来自内存中的运行表，不额外查库。
     */
    private boolean running;

    /**
     * 是否为临时会话（工作区落在临时父目录内）。
     *
     * <p>前端据此在侧栏与顶栏打「临时」标记：临时会话的工作区名是自动生成的可读名，
     * 用户需要能一眼分辨「这是我随便试的」还是「这是我真正的项目」——两者的产物去留完全不同
     * （删临时会话会连目录一起清掉）。
     *
     * <p>判据取自路径（{@code TempSessionService#isTempPath}）而不是新增一个标记列：
     * 与删除时的清理判据保持同一把尺子，避免「显示是临时、删除却不清理」这类错位。
     */
    private boolean temp;

    /**
     * 临时会话的工作目录里现有多少文件 / 共多少字节。
     *
     * <p>只对临时会话有值（非临时会话恒为 0）：删除临时会话会连目录一起递归清理，
     * 前端据此在确认框里说清「会一并删掉 N 个文件（约 M）」，而不是一句空泛的
     * 「删除后不可恢复」——用户根本不知道自己删的是什么。
     */
    private long tempFileCount;

    private long tempTotalBytes;

    /**
     * 该会话是否已被软删除（已移入「最近删除」）。
     *
     * <p>为什么需要下发给前端：用户端可能正打开着某个会话，而管理员在后台把它删了。
     * 前端靠「会话主列表里找不到」是判断不出来的——群角色沙箱会话本来就不在列表里。
     * 有了这个标记，前端可以在轮询/心跳时明确得知「我正看着的这条已经没了」，
     * 从而提示用户并退出该会话，而不是让他继续对着一个已删除会话发消息。
     *
     * <p>默认 false，且不进全参构造：避免影响既有 14 参调用点，
     * 由 {@code toVO} 在需要时用 setter 补上。
     */
    private boolean deleted;

    /**
     * 所属 Agent id；null 表示管理模式的普通会话（老功能）。
     *
     * <p>声明在全参构造的末尾（deleted 之后），因此「兼容既有构造」仍然只需要在
     * 最后补一个 null，既有调用点无需改动。
     *
     * <p>前端据此区分「这条会话来自 Agent 对话页」还是「管理模式」——两边的会话列表
     * 互相看不见（见 {@code SessionService#list} 的过滤条件）。
     */
    private Long agentId;

    /** 兼容既有构造（无工作区路径、无服务器绑定、非临时会话）。 */
    public SessionVO(
            Long id,
            String uuid,
            String title,
            String permission,
            Long workspaceId,
            String time,
            LocalDateTime updatedAt) {
        this(
                id,
                uuid,
                title,
                null,
                permission,
                workspaceId,
                null,
                null,
                null,
                time,
                updatedAt,
                false,
                false,
                0,
                0,
                false,
                // agentId：老调用点不涉及 Agent，恒为 null
                null);
    }

    /**
     * 14 参构造（不含 userId 与 deleted）。
     *
     * <p>为什么需要它：{@code @AllArgsConstructor} 会随字段增加而变化（当前已到 16 参），
     * 而 {@code SessionService} 里有一处按 14 参调用。显式声明这个重载，既保住既有调用点，
     * 又让「userId / deleted 由调用方按需 setter 补」这件事在签名上看得见。
     */
    public SessionVO(
            Long id,
            String uuid,
            String title,
            String permission,
            Long workspaceId,
            String workspacePath,
            Long serverId,
            String serverName,
            String time,
            LocalDateTime updatedAt,
            boolean running,
            boolean temp,
            long tempFileCount,
            long tempTotalBytes) {
        this(
                id,
                uuid,
                title,
                null,
                permission,
                workspaceId,
                workspacePath,
                serverId,
                serverName,
                time,
                updatedAt,
                running,
                temp,
                tempFileCount,
                tempTotalBytes,
                false,
                // agentId：由 toVO 用 setter 补，这里走兼容构造恒为 null
                null);
    }
}
