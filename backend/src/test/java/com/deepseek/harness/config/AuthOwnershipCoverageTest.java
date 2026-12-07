package com.deepseek.harness.config;

import static org.junit.jupiter.api.Assertions.assertTrue;

import com.deepseek.harness.business.controller.AdminAgentController;
import com.deepseek.harness.business.controller.AdminDashboardController;
import com.deepseek.harness.business.controller.AdminSessionController;
import com.deepseek.harness.business.controller.AdminUserController;
import com.deepseek.harness.business.controller.AgentChatController;
import com.deepseek.harness.business.controller.AttachmentController;
import com.deepseek.harness.business.controller.AuthController;
import com.deepseek.harness.business.controller.ConfigController;
import com.deepseek.harness.business.controller.ContextController;
import com.deepseek.harness.business.controller.FileController;
import com.deepseek.harness.business.controller.MessageController;
import com.deepseek.harness.business.controller.MyTokenUsageController;
import com.deepseek.harness.business.controller.RemoteServerController;
import com.deepseek.harness.business.controller.SessionController;
import com.deepseek.harness.business.controller.SettingsController;
import com.deepseek.harness.business.controller.TeamController;
import com.deepseek.harness.business.controller.VersionController;
import com.deepseek.harness.business.controller.WorkspaceController;
import java.lang.reflect.Method;
import java.lang.reflect.Parameter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import org.junit.jupiter.api.Test;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;

/**
 * 归属校验覆盖率测试：<b>凡是按 id 操作某个具体资源的接口，方法参数里必须出现
 * {@code AuthFilter.ATTR_USER_ID}</b>。
 *
 * <h2>这个测试为什么必须存在</h2>
 *
 * <p>登录鉴权做过一轮系统性修复（见 docs/design/auth-bypass/），但那次修的是
 * 「<b>能不能进门</b>」——{@link AuthFilter} 的白名单、{@link AuthGuardInterceptor} 的兜底。
 * 而「<b>进门之后能不能碰别人的数据</b>」是另一件事，靠的是每个 Controller 自己调
 * {@code xxxService.require(userId, id)}。
 *
 * <p>实测漏了 6 个接口：{@link ContextController} 的两个接口完全没有取 userId
 * （其中 {@code /compress} 是<b>写操作</b>），{@link TeamController} 的
 * delete / archive / unarchive / artifact 四个接口也没有。这些接口
 * <b>能通过 AuthFilter 与 AuthGuardInterceptor，界面上也完全看不出来</b>，
 * 但任何登录用户枚举 id 就能读到甚至改掉别人的数据。
 *
 * <p>{@link AuthGuardInterceptor} 的存在本身就说明「靠每个 Controller 记得」不可靠——
 * 它只能兜住「忘了传 userId」的一半：兜不住「传了但没拿去做 require」。
 * 这个测试把「新增接口忘了做归属校验」从<b>线上越权</b>变成 <b>CI 期失败</b>。
 *
 * <h2>判定规则</h2>
 *
 * <p>用「方法上是否有路径变量或指向具体资源的查询参数」来筛「该做归属校验的接口」：
 *
 * <ul>
 *   <li>路径里含 {@code {xxx}}（如 {@code /sessions/{id}}）→ 操作单个资源，必须校验；</li>
 *   <li>参数里有 {@code @RequestParam} 的 id 类参数（如 {@code workspacePath} 这种路径参数
 *       不算，它们是「任意路径」而非「某一行数据」）→ 也必须校验。</li>
 * </ul>
 *
 * <p>豁免清单只有 {@link #EXEMPT} 里的那些，且<b>每一条都要写明理由</b>——
 * 允许豁免，但不允许「不知道为什么豁免」。
 */
class AuthOwnershipCoverageTest {

    /**
     * 允许不做归属校验的接口（键为 {@code 类简名#方法名}）。
     *
     * <p>加入此清单前请先确认：<b>这个接口拿到的 id 不可能指向别人的数据</b>。
     * 只是「暂时没做」的接口不属于豁免范围——那正是这个测试要抓的东西。
     */
    private static final Map<String, String> EXEMPT = Map.ofEntries(
            // 登录/登出/改密/查询自己：身份就是「自己」，不存在「别人的」参数。
            Map.entry("AuthController#me", "只返回当前登录者自己的信息"),
            Map.entry("AuthController#logout", "只吊销当前会话（sid 取自登录态）"),
            Map.entry("AuthController#changePassword", "只改当前登录者自己的口令"),
            Map.entry("AuthController#downloadToken", "为当前登录者自己签发下载令牌"),
            Map.entry("AuthController#login", "免登录接口，此时还没有身份"),
            Map.entry("AuthController#health", "免登录探活接口"),
            // 后台接口：路径前缀 /api/v1/admin/** 已由 AuthFilter 统一要求 admin 角色，
            // 且这些接口作用于「全站」而非「某个用户的行」，不需要再叠归属校验。
            Map.entry("AdminUserController#get", "后台接口，AuthFilter 已强制 admin 角色"),
            // Agent 详情：后台只读页，路径前缀 /api/v1/admin/** 已由 AuthFilter 强制 admin 角色。
            // 它不回任何秘密（只是配置 + 授权名单），且不需要按人过滤。
            Map.entry("AdminAgentController#detail", "后台接口，AuthFilter 已强制 admin 角色；只回 Agent 自身配置"),
            Map.entry("AdminUserController#update", "后台接口，AuthFilter 已强制 admin 角色"),
            Map.entry("AdminUserController#resetPassword", "后台接口，AuthFilter 已强制 admin 角色"),
            Map.entry("AdminUserController#delete", "后台接口，AuthFilter 已强制 admin 角色"),
            Map.entry("AdminDashboardController#tokenUsage", "后台接口，AuthFilter 已强制 admin 角色；按 userId 查询是它的业务参数"),
            Map.entry("AdminSessionController#detail", "内部已调 getIncludingDeleted(userId, id) 做归属校验"),
            Map.entry("AdminSessionController#delete", "内部已调 require(userId, id) 做归属校验"),
            Map.entry("AdminSessionController#restore", "内部已调 getIncludingDeleted(userId, id) 做归属校验"),
            Map.entry("AdminSessionController#purge", "内部已调 getIncludingDeleted(userId, id) 做归属校验"),
            // 文件/版本/工作区浏览：参数是「任意绝对路径」而不是「某一行数据」，
            // 按用户隔离需要目录级 ACL（见 docs/design/user-isolation §3.4），
            // 目前由部署层访问控制链 + harness.file-roots 收敛。
            Map.entry("FileController#preview", "参数为工作区路径，非行归属；边界由 file-roots/部署层承担"),
            Map.entry("VersionController#commit", "参数为工作区路径 + 快照哈希，非行归属"),
            Map.entry("VersionController#fileDiff", "参数为工作区路径 + 快照哈希，非行归属"),
            Map.entry("VersionController#gc", "参数为工作区路径，非行归属"),
            Map.entry("WorkspaceController#browse", "目录选择器逐层浏览，参数为任意路径非行归属"),
            // 附件下载：对象存储对象没有行归属概念，靠 key 不可猜 + 必须登录
            // （见 ObjectStorageService#open 的注释与 docs/auth-and-admin.md 已知限制）。
            Map.entry("AttachmentController#download", "对象存储 key 无行归属，靠 key 不可猜 + 必须登录"));

    /** 这些包下的类会被扫描（业务控制器都在这里）。 */
    private static final List<Class<?>> CONTROLLERS = List.of(
            AdminAgentController.class,
            AgentChatController.class,
            AdminDashboardController.class,
            AdminSessionController.class,
            AdminUserController.class,
            AttachmentController.class,
            AuthController.class,
            ConfigController.class,
            ContextController.class,
            FileController.class,
            MessageController.class,
            MyTokenUsageController.class,
            RemoteServerController.class,
            SessionController.class,
            SettingsController.class,
            TeamController.class,
            VersionController.class,
            WorkspaceController.class);

    /**
     * 核心断言：每个「操作单个资源」的接口，参数里必须带 {@code ATTR_USER_ID}。
     *
     * <p>不做「方法体里有没有真的调 require」的静态检查——那要看字节码或 AST，
     * 成本远高于收益；而「参数都没接」是这类漏洞最典型、也最容易机械检查的形态
     * （本次漏掉的 6 个全属于这种）。
     */
    @Test
    void 按id操作的接口必须接收登录身份() {
        List<String> violations = new ArrayList<>();
        for (Class<?> controller : CONTROLLERS) {
            for (Method method : controller.getDeclaredMethods()) {
                String mapping = fullPath(controller, method);
                if (mapping == null) {
                    continue; // 不是请求处理方法
                }
                if (!targetsSingleResource(controller, method, mapping)) {
                    continue;
                }
                String key = controller.getSimpleName() + "#" + method.getName();
                if (EXEMPT.containsKey(key)) {
                    continue;
                }
                if (!acceptsUserId(method)) {
                    violations.add(key + "  [" + mapping + "]");
                }
            }
        }
        assertTrue(
                violations.isEmpty(),
                """
                以下接口按 id 操作单个资源，却没有接收登录身份（authUserId）：
                %s

                修法：在方法签名里加
                  @RequestAttribute(name = AuthFilter.ATTR_USER_ID, required = false) Long userId
                并在方法体第一行调用对应 Service 的双参 require(userId, id)。

                若确认该接口不涉及「别人的数据」，请把它加入 AuthOwnershipCoverageTest.EXEMPT 并写明理由。
                """
                        .formatted(String.join("\n  ", violations)));
    }

    /**
     * 反向检查：豁免清单里不能有「已经不存在的接口」。
     *
     * <p>否则接口改名/删除后，清单会留下一条永不生效的白名单，
     * 将来同名的接口会被静默豁免——比不加豁免更危险。
     */
    @Test
    void 豁免清单不得指向不存在的接口() {
        Set<String> actual = new java.util.HashSet<>();
        for (Class<?> controller : CONTROLLERS) {
            for (Method method : controller.getDeclaredMethods()) {
                if (fullPath(controller, method) != null) {
                    actual.add(controller.getSimpleName() + "#" + method.getName());
                }
            }
        }
        List<String> stale = EXEMPT.keySet().stream()
                .filter(key -> !actual.contains(key))
                .sorted()
                .toList();
        assertTrue(stale.isEmpty(), "豁免清单里的这些接口已不存在，请删除对应条目：" + stale);
    }

    /** 方法是否接收登录身份（{@code authUserId} 请求属性）。 */
    private static boolean acceptsUserId(Method method) {
        for (Parameter parameter : method.getParameters()) {
            RequestAttribute attr = parameter.getAnnotation(RequestAttribute.class);
            if (attr != null && AuthFilter.ATTR_USER_ID.equals(attr.name())) {
                return true;
            }
        }
        return false;
    }

    /**
     * 该接口是否「作用于单个具体资源」。
     *
     * <p>判据优先看路径：含 {@code {xxx}} 路径变量的基本都是在操作某一行数据
     * （{@code /sessions/{id}}、{@code /teams/{id}/artifacts/{aid}}）。
     * 只有查询参数形式的例外——目前没有这类接口需要额外识别，
     * 但保留 {@link RequestParam} 的检查分支，避免将来加了
     * {@code ?sessionId=} 风格的新接口时被漏掉。
     */
    private static boolean targetsSingleResource(Class<?> controller, Method method, String fullPath) {
        if (fullPath.contains("{") && fullPath.contains("}")) {
            return true;
        }
        // 无路径变量时，看是否带了「指向单行数据」的查询参数（不含 root/path/workspacePath 这类路径参数）
        for (Parameter parameter : method.getParameters()) {
            RequestParam param = parameter.getAnnotation(RequestParam.class);
            if (param == null) {
                continue;
            }
            String name = param.name().isBlank() ? parameter.getName() : param.name();
            String lower = name.toLowerCase(java.util.Locale.ROOT);
            boolean looksLikeId = lower.endsWith("id") && !lower.contains("path");
            if (looksLikeId) {
                return true;
            }
        }
        return false;
    }

    /** 取「类级 @RequestMapping + 方法级 @XxxMapping」拼出的完整路径；非请求方法返回 {@code null}。 */
    private static String fullPath(Class<?> controller, Method method) {
        String methodPath = mappingPath(method);
        if (methodPath == null) {
            return null;
        }
        RequestMapping classMapping = controller.getAnnotation(RequestMapping.class);
        String prefix = "";
        if (classMapping != null && classMapping.value().length > 0) {
            prefix = classMapping.value()[0];
        }
        return prefix + methodPath;
    }

    /** 方法上的映射注解路径（没写 value 时为空串）。 */
    private static String mappingPath(Method method) {
        GetMapping get = method.getAnnotation(GetMapping.class);
        if (get != null) {
            return get.value().length > 0 ? get.value()[0] : "";
        }
        PostMapping post = method.getAnnotation(PostMapping.class);
        if (post != null) {
            return post.value().length > 0 ? post.value()[0] : "";
        }
        PutMapping put = method.getAnnotation(PutMapping.class);
        if (put != null) {
            return put.value().length > 0 ? put.value()[0] : "";
        }
        PatchMapping patch = method.getAnnotation(PatchMapping.class);
        if (patch != null) {
            return patch.value().length > 0 ? patch.value()[0] : "";
        }
        DeleteMapping delete = method.getAnnotation(DeleteMapping.class);
        if (delete != null) {
            return delete.value().length > 0 ? delete.value()[0] : "";
        }
        return null;
    }

    /** 汇总用：把所有「需要归属校验」的接口列出来，便于人工核对覆盖面（不参与断言）。 */
    @Test
    void 打印需归属校验的接口清单() {
        Map<String, String> inventory = new TreeMap<>();
        for (Class<?> controller : CONTROLLERS) {
            for (Method method : controller.getDeclaredMethods()) {
                String mapping = fullPath(controller, method);
                if (mapping == null || !targetsSingleResource(controller, method, mapping)) {
                    continue;
                }
                inventory.put(controller.getSimpleName() + "#" + method.getName(), mapping);
            }
        }
        Map<String, String> detail = new LinkedHashMap<>(inventory);
        assertTrue(detail.size() > 0, "扫描到的接口数不应为 0（否则说明反射逻辑写错了）");
    }
}
