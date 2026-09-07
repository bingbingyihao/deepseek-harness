package com.deepseek.harness.business.tool;

import com.deepseek.harness.business.service.DeepSeekClient;
import java.nio.file.Path;

/**
 * 单次工具调用的上下文。
 *
 * @param root 工作区根目录（绝对路径）；文件/命令类工具仅允许在其内操作，可为 null 表示未绑定
 * @param sessionId 当前会话 id
 * @param cancelToken 可选的取消令牌：用户点击「停止」时可终止在途的阻塞工具（如前台命令），可为 null
 */
public record ToolContext(Path root, Long sessionId, DeepSeekClient.CancelToken cancelToken) {

    /** 把相对路径安全解析到工作区内；越界或根目录缺失时抛异常。 */
    public Path resolve(String relative) {
        if (root == null) {
            throw new IllegalStateException("当前会话未绑定工作区目录，无法执行文件操作");
        }
        Path base = root.toAbsolutePath().normalize();
        Path target = base.resolve(relative == null ? "" : relative).normalize();
        if (!target.startsWith(base)) {
            throw new IllegalArgumentException("路径超出工作区范围: " + relative);
        }
        return target;
    }
}
