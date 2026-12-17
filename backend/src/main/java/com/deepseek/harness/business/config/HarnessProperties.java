package com.deepseek.harness.business.config;

import java.util.List;
import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/** 本地服务安全配置（application.yml 中 harness.*），用于收敛本机高权限 API 的暴露面。 */
@Data
@Component
@ConfigurationProperties(prefix = "harness")
public class HarnessProperties {

    /** 本地访问令牌：配置后所有 /api 请求须携带 X-Harness-Token 请求头；留空表示不校验（开发模式）。 */
    private String authToken = "";

    /** 允许的 Host（主机名，不含端口）；仅对来自回环地址的请求生效，用于防 DNS Rebinding。 */
    private List<String> allowedHosts = List.of("localhost", "127.0.0.1", "::1");

    /** CORS 允许的跨域来源（精确匹配，禁止通配）。 */
    private List<String> corsAllowedOrigins = List.of(
            "http://localhost:5173", "http://127.0.0.1:5173", "http://localhost:48037", "http://127.0.0.1:48037");

    /**
     * 无需本地访问校验即可访问的路径前缀（默认空：所有请求都须通过 Token/Host/Origin 校验）。
     *
     * <p>仅在确实需要对外公开某个端点（如将来的健康检查）时按前缀填写；
     * 不要填入 /api 下的路径——那会重新打开被收敛的高权限接口。
     */
    private List<String> authExemptPaths = List.of();

    /**
     * 文件编辑器（{@code /api/v1/files/*}）允许作为 root 的目录白名单。
     *
     * <p>默认为空 = 不额外限制，保持「用户主动打开任意本地文件夹进行编辑」的既有产品行为；
     * 该能力的安全性依赖访问控制链（令牌 + Host/Origin 白名单 + 默认仅回环监听）。
     * 如需把编辑器收敛到固定目录（如仅允许项目目录），在此填入目录绝对路径：
     * 配置后 root 必须位于其中某个目录之内（按真实路径比较，可拦住符号链接绕行）。
     */
    private List<String> fileRoots = List.of();

    /** MCP stdio 允许的启动命令（可执行文件名，忽略大小写与 .exe/.cmd 等扩展名）。 */
    private List<String> mcpAllowedCommands = List.of(
            "npx", "node", "npm", "python", "python3", "uvx", "uv", "deno", "bun", "java", "git", "sh", "bash",
            "docker");

    /**
     * MCP Streamable HTTP 允许访问的主机白名单（不含端口，忽略大小写）。
     *
     * <p>不在白名单内的主机一律按 SSRF 规则拦截内网/回环/保留地址（与图片识别同一套判定，见 PublicHostGuard）。
     * 默认放行本机（本机自建 MCP Server 是常见用法），如需访问其他内网地址请显式加入本列表。
     */
    private List<String> mcpAllowedHosts = List.of("localhost", "127.0.0.1", "::1");

    /**
     * 图片识别端点的允许主机白名单（不含端口，忽略大小写）。
     *
     * <p>与 {@link #mcpAllowedHosts} 同一语义：不在白名单内的主机按 SSRF 规则拦截内网/回环/保留地址，
     * 默认放行本机（本地部署 Ollama / LM Studio 等 OpenAI 兼容端点属常见用法）；确需访问其他
     * 内网地址时由用户显式加入本列表。
     */
    private List<String> visionAllowedHosts = List.of("localhost", "127.0.0.1", "::1");

    /** run_command / 后台进程子进程在基础白名单之外额外继承的宿主环境变量名（默认不追加）。 */
    private List<String> commandEnvAllowKeys = List.of();

    /**
     * 模型 API 调用时是否跳过 TLS 证书校验（默认 {@code false}，即严格校验）。
     *
     * <p><b>为什么需要这个开关</b>：内网自建的 OpenAI 兼容端点（vLLM、Ollama、各类网关）
     * 常用自签证书，甚至直接用 IP + HTTPS。Java 默认会校验证书链与主机名，
     * 于是报 {@code No subject alternative names matching IP address 1.2.3.4 found}
     * —— 这类错误信息完全指不到「证书问题」，排查成本很高。
     *
     * <p><b>风险</b>：开启后无法防御中间人攻击，仅应在「目标是你自己掌控的内网服务」时使用。
     * 因此默认关闭，且通过环境变量 {@code HARNESS_LLM_INSECURE_SKIP_VERIFY=true} 显式开启。
     */
    private boolean llmInsecureSkipVerify = false;

    /**
     * 数据目录（存放凭证加密主密钥等本地敏感文件）；留空时用 {@code ${user.home}/.deepseek-harness}。
     *
     * <p>桌面版通过 {@code DEEPSEEK_HARNESS_DATA_DIR} 指向 Electron 的 userData 目录，与配置文件同处一地。
     */
    private String dataDir = "";

    /**
     * 凭证加密主密钥（环境变量 {@code HARNESS_SECRET_KEY}）；<b>不落库</b>。
     *
     * <p>配置后按 SHA-256 派生 AES-256 密钥；留空则在 {@link #dataDir} 下生成随机密钥文件
     * （见 {@code CryptoService}）。该值变更会导致已保存的服务器密码无法解密。
     */
    private String cryptoKey = "";

    /**
     * 临时会话的父目录：新建「临时会话」时会在其下以会话 uuid 建一个子目录作为工作区。
     *
     * <p>留空时取 {@code ${harness.data-dir}/temp_dir}（未配置 data-dir 则为
     * {@code ${user.home}/.deepseek-harness/temp_dir}）。
     * 这类会话的产物是临时的，可随时删除，不污染用户自己的项目目录。
     */
    private String tempSessionDir = "";

    /**
     * 单轮用户消息内允许的最大模型调用轮次（对应 {@code harness.max-tool-rounds}）。
     *
     * <p>它是「模型陷在工具循环里出不来」的兜底阀门，而非功能上限：正常任务几十轮内必然收敛。
     * 达到上限时本轮会正常收尾并提示用户，不再无限跑下去。
     *
     * <p>取值需为正数；配置为 0 或负数时回退到 5000（见 {@code ChatStreamService}）。
     */
    private int maxToolRounds = 5000;

    /**
     * 团队协作的根目录：每个群在其下按群 uuid 建一个独立目录。
     *
     * <p>留空时取 {@code ${harness.data-dir}/teams}（未配置 data-dir 则为
     * {@code {user.home}/.deepseek-harness/teams}）。
     *
     * <p>目录结构就一层：{@code {root}/{群uuid}/} 即该群的工作目录，
     * 群里所有成员（组长与帮手）共用它——不再有 per-role 沙箱，也不需要 shared/ 中转区。
     * 成员之间的隔离交给工作区目录边界（既有工具层本来就有），而不是业务层的角色权限。
     */
    private String teamWorkDir = "";

    /**
     * Agent 对话页的会话根目录：每个 Agent 会话在其下按会话 uuid 建一个独立子目录。
     *
     * <p>留空时取 {@code ${harness.data-dir}/agent_workspaces}（未配置 data-dir 则为
     * {@code {user.home}/.deepseek-harness/agent_workspaces}）。
     *
     * <p>目录结构：{@code {root}/{会话uuid}/}。用会话 uuid 而不是「用户 id + agent id」命名，
     * 是为了让<b>同一 Agent 的多次对话互不干扰</b>（用户常同时开两个话题），
     * 也让删除单个会话时的清理判据与 {@code TempSessionService} 完全一致
     * （只认 UUID 形态的目录名，杜绝递归删错）。
     *
     * <p><b>为什么不复用 {@code temp-session-dir}</b>：临时会话的语义是「可弃」，
     * 删会话即清目录；而 Agent 会话的产物常常是用户要留着的成果，
     * 混在同一个父目录里会让「清理临时目录」这类运维动作误伤 Agent 产物。
     */
    private String agentSessionDir = "";

    /**
     * 单个成员单次执行的最长等待时间（秒），超时按失败处理并告知用户。
     *
     * <p>必须有这个上限：一个成员卡在工具循环里出不来时，整个群会停在「某某正在处理」，
     * 用户既看不到进展、也无法确认下一步。超时后该任务标记为失败，组长据此决定重派还是问用户。
     */
    private int teamTaskTimeoutSeconds = 18000;

    /**
     * 一轮用户消息内，组长最多决策几次（每次决策 = 一批派活 + 一次复盘）。
     *
     * <p>这是兜底闸而不是流程闸：组长想推进多少批由它自己定，
     * 但一旦陷进「派活→结论不达标→重派」的循环，没有硬上限就会整轮跑不完，
     * 用户既看不到中断点也没机会纠偏。达到上限后本轮停止并把决定权交回用户。
     */
    private int teamMaxStepsPerTurn = 20;

    /**
     * 单批允许同时开跑的任务数上限（默认 10）。
     *
     * <p>并行是这套功能「不像流水线」的关键：组长会把互不依赖的活一起派出去，
     * 三个帮手同时干活远比一个一个排队快。但并发不能无界——
     * 群里同时冒十几条消息用户看不过来，模型调用成本也会失控。
     *
     * <p>组长可以在计划的单批里派任意多个，超出的部分由调度器顺延到下一批，
     * 而不是直接丢弃或报错（用户的活还是会被干，只是慢一点）。
     *
     * <p>实际生效值还会被 {@link TeamRoles#MAX_PARALLEL} 夹一层硬上限。
     */
    private int teamMaxParallel = 10;

    /**
     * 拼给成员的群消息上下文条数上限（从最新往前取）。
     *
     * <p>不给成员灌全量历史：长项目几万字全塞进去既贵，也会让成员分不清哪些是它的活。
     * 「最近 N 条 + 已有交付物清单」已足够它接上上下文。
     */
    private int teamContextMessages = 200;

    /**
     * GMSSH 的访问地址（环境变量 {@code HARNESS_GMSSH_URL}），形如 {@code http://127.0.0.1:8081}。
     *
     * <p>留空表示<b>没有部署 GMSSH</b>，前端不显示「打开 GMSSH」入口。这是一个纯跳转地址：
     * 后端不代理它、也不探测它的可达性——GMSSH 是独立进程，前端只做一次整页跳转。
     *
     * <p>为什么不把它反向代理到本项目 Nginx 的 {@code /gmssh/} 子路径：GMSSH 的
     * {@code www/index.html} 资源引用全是 {@code /assets/}、{@code /appcenter/} 这类绝对
     * 路径，挂到子路径下会整站 404，而它本身没有可配置的 base 路径。
     */
    private String gmsshUrl = "";

    /**
     * 登录令牌有效期（小时，默认 168 = 7 天）。
     *
     * <p>用户端与管理端共用同一套令牌，因此这个值同时决定两边的登录保持时长。
     * 配成 0 或负数时回退到 168（见 {@code TokenService}）。
     */
    private int authTokenTtlHours = 168;

    /**
     * 是否开启登录校验（默认开启）。
     *
     * <p>保留这个开关只有一个用途：<b>老部署升级时的平滑过渡</b>。
     * 跑了很久的环境里可能没有 {@code sys_user} 表、也没人知道初始口令，
     * 打开校验会让人直接进不去；此时可临时置 false 恢复旧行为，先把账号建好再打开。
     *
     * <p>注意它<b>不</b>等于「后台管理免登录」——后台接口在任何情况下都要求 admin 角色。
     */
    private boolean loginRequired = true;

    /**
     * 限流相关配置（对应 {@code harness.rate-limit.*}，见 docs/design/rate-limit/）。
     *
     * <p>这里只放「开关与调参」，具体限额（容量、补充速率）写在
     * {@code rate/RateLimitRules} 里：限额与代码语义强绑定（比如「登录按失败次数扣」
     * 不可能通过配置表达），放 yml 只会让人以为改数字就能改语义。
     */
    private RateLimit rateLimit = new RateLimit();

    /**
     * 会话存储相关配置（对应 {@code harness.session.*}，见 docs/design/session-redis/）。
     */
    private Session session = new Session();

    /**
     * 缓存与共享状态的存放位置（对应 {@code harness.cache.type}，环境变量
     * {@code HARNESS_CACHE_TYPE}）。取值：
     *
     * <ul>
     *   <li>{@value Cache#REDIS}（默认）：限流令牌桶与登录会话都放 Redis。
     *       跨实例共享、重启不掉登录，是正式部署的唯一选择；</li>
     *   <li>{@value Cache#MEMORY}：改用进程内实现，<b>不需要安装 Redis</b>。
     *       代价是「重启即丢」与「不能多实例」——只适合单机、桌面版、
     *       或「先把系统跑起来」的过渡阶段。</li>
     * </ul>
     *
     * <p><b>为什么做成显式开关，而不是「连不上 Redis 就自动切内存」</b>：
     * 自动降级会静默改变安全语义——限流计数与登录会话会在无人察觉的情况下
     * 变成「一重启就清零 / 只对当前进程有效」。这种变化必须在部署方知情的前提下发生，
     * 因此这里要求显式声明，并在启动日志里说清楚当前用的是哪种。
     */
    private Cache cache = new Cache();

    /** 缓存/共享状态配置。 */
    @Data
    public static class Cache {

        /** 用 Redis（默认）：跨实例共享 + 重启不掉登录。 */
        public static final String REDIS = "redis";

        /** 用进程内内存实现：不依赖任何外部中间件，但重启即丢、不跨实例。 */
        public static final String MEMORY = "memory";

        /**
         * 存放位置：{@code redis} / {@code memory}。
         *
         * <p>非法值一律回落到 {@code redis}：这是历史行为，也是最安全的默认
         * （不会被一个拼写错误悄悄降级成「重启掉登录」）。真正生效的类型会打在启动日志里。
         */
        private String type = REDIS;

        /** 是否使用内存实现（供条件装配与启动告警共用的唯一判定入口）。 */
        public boolean isMemory() {
            return MEMORY.equalsIgnoreCase(type == null ? null : type.trim());
        }

        /**
         * 规范化后的类型名（用于日志展示）。
         *
         * <p>把「非法值回落」这件事收在这里，避免调用方各写一遍三元表达式。
         */
        public String effectiveType() {
            return isMemory() ? MEMORY : REDIS;
        }
    }

    /**
     * 会话签名密钥（环境变量 {@code HARNESS_SESSION_SECRET}）。
     *
     * <p><b>与 {@code harness.auth-token} 的关系</b>：两者都能当会话签名密钥，
     * 取值优先级为 {@code session-secret} → {@code auth-token} → 数据目录密钥文件。
     * 保留 {@code auth-token} 这一级是为了让「已经设了 HARNESS_TOKEN 的老部署」
     * 升级后不用改任何配置。
     *
     * <p><b>与 {@code crypto-key} 的区别</b>：那个是「存储加密」主密钥，
     * 这个是「会话签名」密钥，用途不同、旋转时机不同，因此分开存——
     * 换存储密钥不该导致全员掉线，反之亦然。
     */
    private String sessionSecret = "";

    /** 会话配置。 */
    @Data
    public static class Session {

        /**
         * 是否强制「令牌必须能在 Redis 里查到会话」。
         *
         * <p>默认开启。关掉后退回「纯签名校验」的老行为——令牌一经签发就在有效期内始终可用，
         * 登出与强制下线随之失效。<b>只用于回滚/排障</b>，启动时会打 WARN。
         */
        private boolean required = true;

        /**
         * 活跃会话的续期阈值（占 TTL 的比例）。
         *
         * <p>剩余 TTL 低于 {@code TTL × 该值} 时把 TTL 重置回满值。
         * 取 0.33 的理由：既让活跃用户不掉线，又避免「每个请求都写 Redis」的写放大——
         * 只有约 1/3 的请求（且是间隔较久的那些）会真正触发续期。
         *
         * <p>配成 0 或负数表示不续期（用户到点必掉线）；配成 &gt;=1 等于每次请求都续。
         */
        private double renewThreshold = 0.33;
    }

    /** 限流配置。 */
    @Data
    public static class RateLimit {

        /**
         * 总开关，默认开启。
         *
         * <p>关掉后所有规则放行，仅用于排障。启动时会打 WARN——
         * 不这样的话「限流被关了」这件事在日志里看不出来。
         */
        private boolean enabled = true;

        /**
         * 全局倍数：把代码里声明的容量与速率统一放大/缩小。
         *
         * <p>存在理由：容量与速率是「什么算滥用」的语义常量，写死在代码里更可读；
         * 但机器规格差异（4 核 vs 32 核）需要微调，给一个全局倍数比逐条改代码更实际。
         *
         * <p>取值需 &gt; 0；配置成 0 或负数时按 1.0 处理（见 {@code RateLimitRules}）。
         */
        private double multiplier = 1.0;

        /**
         * Redis 不可用时，<b>非登录接口</b>是否放行。
         *
         * <p>登录 / 改密接口<b>不受此项影响</b>：它们恒定 fail-closed（Redis 挂了就 503）。
         * 理由是登录是唯一能拿到凭证的入口，宁可暂时登不上，也不能让对方无限撞库；
         * 而业务接口因为限流组件故障整体 503，影响面远大于「被多刷几次」。
         */
        private boolean failOpenWhenRedisDown = true;

        /**
         * 是否信任 {@code X-Forwarded-For}（默认不信任）。
         *
         * <p>部署在 nginx 后面时 {@code getRemoteAddr()} 永远是 nginx 的地址，
         * 按 IP 限流会退化成「全站共用一个桶」。但 XFF 是客户端可伪造的，
         * 所以默认关掉，确认前面有可信反代时再打开。
         *
         * <p>打开后取 XFF 的<b>最后一跳</b>（由可信反代追加的那个），不是第一个（客户端可控）。
         */
        private boolean trustForwardedFor = false;

        /** 限流 key 总数告警阈值：超过时打 WARN，提示排查是否有扫段/异常流量。 */
        private int keyCountWarnThreshold = 100_000;
    }
}
