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
 */
public record ToolContext(Path root, Long sessionId, DeepSeekClient.CancelToken cancelToken) {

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
