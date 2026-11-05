package com.deepseek.harness.business.config;

import java.util.List;
import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * 对话级本地版本管理配置（application.yml 中 {@code harness.version-control.*}）。
 *
 * <p>功能定位：每次对话结束后，如果工作区里的文件发生了变更，就在<b>本地</b>自动打一次提交，
 * 让用户可以回看「这轮对话把哪些文件改成了什么样」。它只是一份便于查阅的历史快照，
 * 与用户项目自身的 git 仓库、与远程托管平台都没有任何关系。
 *
 * <p>为什么仓库目录要独立配置（{@link #dir}）：如果直接在工作区里 {@code git init}，
 * 会污染用户的项目目录（多出一个 .git、可能和用户已有仓库打架、还会被导出 ZIP / 文件树看到）。
 * 因此这里采用「git-dir 与 work-tree 分离」的做法：提交数据全部落在 {@link #dir} 下，
 * 工作区里一个字节都不会多出来。
 *
 * <p>可用环境变量覆盖（见 application.yml 中的占位符）：
 * {@code HARNESS_VERSION_CONTROL_ENABLED}、{@code HARNESS_VERSION_CONTROL_DIR}。
 */
@Data
@Component
@ConfigurationProperties(prefix = "harness.version-control")
public class VersionControlProperties {

    /**
     * 是否启用对话级版本管理（默认启用）。
     *
     * <p>默认开启但<b>全程失败可忽略</b>：没装 git、目录不可写、仓库被锁等情况只会记一条日志，
     * 绝不影响对话、工具调用与落库。想彻底关掉再置为 false。
     */
    private boolean enabled = true;

    /**
     * 版本仓库根目录（所有工作区的独立仓库都建在这个目录下）。
     *
     * <p>留空时取 {@code ${harness.data-dir}/version-control}
     * （未配置 data-dir 则为 {@code ${user.home}/.deepseek-harness/version-control}）。
     */
    private String dir = "";

    /** 首次需要时是否自动 {@code git init}（关掉后只能手动初始化，一般不关）。 */
    private boolean autoInit = true;

    /** 快照提交使用的作者名（本地快照不需要真实身份，避免依赖用户的 git 全局配置）。 */
    private String authorName = "DeepSeek Harness";

    /** 快照提交使用的作者邮箱。 */
    private String authorEmail = "harness@localhost";

    /** git 可执行文件名（可用绝对路径，如 Windows 上指定 git.exe 的完整位置）。 */
    private String gitExecutable = "git";

    /** 单条 git 命令的超时秒数；超时即终止进程树并放弃本次快照。 */
    private int timeoutSeconds = 30;

    /**
     * 单次快照允许的最大变更文件数。
     *
     * <p>它不是安全上限，而是防止「一次对话把几万个文件塞进历史」的兜底：未排除的大型目录
     * （用户自定义规则改错、或项目里有本配置还没覆盖的产物目录）一旦入库，既会把历史撑大，
     * 也会让「本轮改了什么」淹没在无关文件里。
     *
     * <p>超过上限时<b>不再放弃本次快照</b>，而是降级为「只保留最可能是源码的文件，其余跳过」
     * （见 {@link #degradeOnMaxFiles}）：放弃快照会让用户完全看不到这一轮的改动，
     * 降级至少留下了最有价值的那部分。0 或负数表示不限制。
     */
    private int maxFiles = 2000;

    /**
     * 变更文件数超过 {@link #maxFiles} 时，是否降级（true，默认）还是直接放弃本次快照（false）。
     *
     * <p>默认降级：宁可给一个「部分快照 + 明确警告」，也不要让这一轮在版本历史里彻底消失。
     */
    private boolean degradeOnMaxFiles = true;

    /**
     * 单个文件的大小上限（字节）。
     *
     * <p>git 本身能存大文件，但把模型产出的二进制/数据文件塞进历史会让仓库迅速膨胀，
     * 而这类文件的「前后文本对比」本来也没有意义。超过即放弃本次快照并记日志
     * （{@code maxFileBytes} 调大即可放行）。
     */
    private long maxFileBytes = 5L * 1024 * 1024;

    /**
     * 写入仓库 {@code info/exclude} 的排除模式（glob，相对工作区根目录；每行一条）。
     *
     * <p>为什么必须排除：这些目录数量巨大（node_modules 动辄几万个文件）、每轮都在变，
     * 一旦进版本库，既会迅速撑大仓库体积，也会让「本轮对话改了什么」淹没在几万个无关文件里。
     *
     * <p>写法说明：目录用 {@code 名字/} 表示匹配任意层级——git 的 exclude 与 .gitignore 同规则，
     * 不含斜杠的名字匹配任意深度，因此 {@code node_modules/} 对 {@code frontend/node_modules} 同样生效。
     *
     * <p>扩充时请保持按语言/工具分组的注释，便于用户按需增删。
     */
    private List<String> excludes = List.of(
            // ---- JS / TS 生态 ----
            "node_modules/",
            "bower_components/",
            ".pnpm-store/",
            ".yarn/cache/",
            ".yarn/unplugged/",
            ".next/",
            ".nuxt/",
            ".svelte-kit/",
            ".angular/",
            ".turbo/",
            ".parcel-cache/",
            ".cache/",
            "dist/",
            "build/",
            "out/",
            // ---- Java / Kotlin ----
            "target/",
            ".gradle/",
            ".m2/",
            "bin/",
            "obj/",
            "*.class",
            // ---- Python ----
            "__pycache__/",
            ".venv/",
            "venv/",
            ".tox/",
            ".mypy_cache/",
            ".ruff_cache/",
            ".pytest_cache/",
            "htmlcov/",
            "coverage/",
            "*.egg-info/",
            // ---- Go / Rust / PHP / Ruby ----
            "vendor/",
            "_build/",
            "deps/",
            "elm-stuff/",
            ".bundle/",
            // ---- Apple / Terraform 等重型产物目录 ----
            "Pods/",
            "DerivedData/",
            ".terraform/",
            // ---- 编辑器与 IDE ----
            ".idea/",
            ".vscode/",
            ".history/",
            // ---- 日志与临时文件 ----
            "logs/",
            "tmp/",
            "*.log",
            // ---- 系统垃圾 ----
            ".DS_Store",
            "Thumbs.db");

    /** 前端 diff 展示时单个文件的字符上限（超出即截断并标注，避免一次传几 MB 内容）。 */
    private int maxDiffChars = 400_000;

    /** 提交列表默认返回的最大条数。 */
    private int maxCommits = 200;
}
