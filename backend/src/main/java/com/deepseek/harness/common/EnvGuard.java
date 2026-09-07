package com.deepseek.harness.common;

import java.util.List;
import java.util.Map;

/**
 * 子进程环境变量白名单工具。
 *
 * <p>启动子进程（工具命令 / MCP stdio）时不继承宿主进程的全部环境变量，
 * 只回填运行常用工具所需的基础变量，避免 DEEPSEEK_API_KEY、HARNESS_TOKEN、
 * 数据源口令等宿主密钥泄漏给被拉起的进程（这些进程的输出最终会回到对话/日志）。
 */
public final class EnvGuard {

    /** 子进程可继承的基础环境变量白名单（含 Windows 与 Unix 常用项）。 */
    public static final List<String> BASE_ENV_KEYS = List.of(
            "PATH",
            "PATHEXT",
            "COMSPEC",
            "HOME",
            "SystemRoot",
            "SystemDrive",
            "WINDIR",
            "TEMP",
            "TMP",
            "USERPROFILE",
            "HOMEDRIVE",
            "HOMEPATH",
            "APPDATA",
            "LOCALAPPDATA",
            "PROGRAMDATA",
            "ProgramFiles",
            "ProgramFiles(x86)",
            "NUMBER_OF_PROCESSORS");

    private EnvGuard() {}

    /** 把基础白名单变量从宿主环境回填进目标环境。 */
    public static void putBase(Map<String, String> env) {
        for (String key : BASE_ENV_KEYS) {
            String value = System.getenv(key);
            if (value != null) {
                env.put(key, value);
            }
        }
    }

    /** 清空 ProcessBuilder 环境后回填基础白名单与配置追加的白名单变量。 */
    public static void whitelist(ProcessBuilder pb, List<String> extraKeys) {
        Map<String, String> env = pb.environment();
        env.clear();
        putBase(env);
        if (extraKeys != null) {
            for (String key : extraKeys) {
                if (key == null || key.isBlank()) {
                    continue;
                }
                String trimmed = key.trim();
                String value = System.getenv(trimmed);
                if (value != null) {
                    env.put(trimmed, value);
                }
            }
        }
    }
}
