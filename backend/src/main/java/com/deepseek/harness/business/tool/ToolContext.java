package com.deepseek.harness.business.tool;

import com.deepseek.harness.business.service.DeepSeekClient;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;

/**
 * 单次工具调用的上下文。
 *
 * @param root 工作区根目录（绝对路径）；文件/命令类工具仅允许在其内操作，可为 null 表示未绑定
 * @param sessionId 当前会话 id
 * @param cancelToken 可选的取消令牌：用户点击「停止」时可终止在途的阻塞工具（如前台命令），可为 null
 * @param serverId 当前会话绑定的远程服务器 id；为 null 表示未绑定，此时所有 ssh_* 工具一律拒绝执行
 *     （fail-closed，绝不退化成「操作本地」或「默认服务器」）
 * @param userId 发起本轮对话的用户 id（可为 null：团队协作等无头运行场景没有登录用户）。
 *     <b>工具访问「按用户隔离」的数据时必须用它</b>——例如记忆（memory_save）、MCP 工具。
 *     为空时这些工具按「不过滤」处理（内部链路语义），因此无头场景不会读到某个具体用户的私有数据。
 */
public record ToolContext(
        Path root, Long sessionId, DeepSeekClient.CancelToken cancelToken, Long serverId, Long userId) {

    /**
     * 兼容构造：未绑定远程服务器、也没有用户上下文（本地文件/命令类工具与既有单测）。
     *
     * <p>显式提供而非依赖补全，是为了让「不传 serverId 就没有远程能力」在代码里一目了然。
     */
    public ToolContext(Path root, Long sessionId, DeepSeekClient.CancelToken cancelToken) {
        this(root, sessionId, cancelToken, null, null);
    }

    /** 兼容构造：已绑定服务器但没有用户上下文。 */
    public ToolContext(Path root, Long sessionId, DeepSeekClient.CancelToken cancelToken, Long serverId) {
        this(root, sessionId, cancelToken, serverId, null);
    }

    /** 是否已绑定远程服务器（ssh_* 工具的唯一执行前提）。 */
    public boolean hasServer() {
        return serverId != null;
    }

    /** 把相对路径安全解析到工作区内；越界、根目录缺失或符号链接逃逸时抛异常。 */
    public Path resolve(String relative) {
        if (root == null) {
            throw new IllegalStateException("当前会话未绑定工作区目录，无法执行文件操作");
        }
        Path base = root.toAbsolutePath().normalize();
        Path target = base.resolve(relative == null ? "" : relative).normalize();
        if (!target.startsWith(base)) {
            throw new IllegalArgumentException("路径超出工作区范围: " + relative);
        }
        ensureNoSymlinkEscape(base, target, relative);
        return target;
    }

    /**
     * 符号链接逃逸防护：若目标或其最近存在的祖先路径经符号链接解析到工作区真实目录之外，拒绝。
     * （工作区内指向「仍位于工作区真实目录内」的符号链接不受影响。）
     */
    private static void ensureNoSymlinkEscape(Path base, Path target, String relative) {
        try {
            Path baseReal = base.toRealPath();
            Path probe = target;
            while (probe != null && !Files.exists(probe, LinkOption.NOFOLLOW_LINKS)) {
                probe = probe.getParent();
            }
            if (probe == null) {
                return; // 理论不可达（base 自身必然存在）；防御性兜底
            }
            Path probeReal = probe.toRealPath();
            if (!probeReal.startsWith(baseReal)) {
                throw new IllegalArgumentException("路径经符号链接指向工作区之外: " + relative);
            }
        } catch (IOException e) {
            // 符号链接循环/权限不可读等：保守拒绝
            throw new IllegalArgumentException("路径解析失败（可能存在符号链接循环）: " + relative);
        }
    }
}
