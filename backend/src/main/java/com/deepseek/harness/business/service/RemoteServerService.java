package com.deepseek.harness.business.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.deepseek.harness.business.dao.RemoteServerMapper;
import com.deepseek.harness.business.pojo.dto.RemoteServerSaveDTO;
import com.deepseek.harness.business.pojo.entity.RemoteServer;
import com.deepseek.harness.business.pojo.vo.RemoteServerVO;
import com.deepseek.harness.common.BizException;
import java.time.LocalDateTime;
import java.util.List;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

/**
 * 远程服务器配置服务（设置-服务器）。
 *
 * <p>三条不可逾越的约定：
 *
 * <ol>
 *   <li><b>密码永不出现在任何返回值里</b>：{@link #toVO} 只给 {@code passwordConfigured}；
 *       唯一的明文出口 {@link #passwordOf} 仅供 SSH 连接层在内存中使用。
 *   <li>密码入库前一律经 {@link CryptoService} 加密；库里不存在明文密码。
 *   <li>主机/端口/用户名三者变更后必须重新确认 host key（清空指纹），
 *       否则改个 host 就能绕过已确认的指纹做中间人。
 * </ol>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class RemoteServerService {

    /** 认证方式白名单。 */
    public static final String AUTH_PASSWORD = "password";

    public static final String AUTH_KEY = "key";

    private final RemoteServerMapper mapper;
    private final CryptoService cryptoService;

    /** 我的服务器列表（设置页）。 */
    public List<RemoteServerVO> list(Long userId) {
        LambdaQueryWrapper<RemoteServer> wrapper = new LambdaQueryWrapper<>();
        Ownership.mine(wrapper, RemoteServer::getUserId, userId);
        return mapper.selectList(wrapper.orderByAsc(RemoteServer::getId)).stream()
                .map(RemoteServerVO::of)
                .toList();
    }

    /** 对模型可见的服务器清单（仅 id + 名称 + 备注，供系统提示与前端选择器使用）。 */
    /**
     * 对模型可见的服务器清单（仅 id + 名称 + 备注）。
     *
     * <p>用 {@link Ownership#owned}（我的 + 历史全局）：升级前的服务器是全局的，
     * 严格按 user_id 过滤会让老部署「服务器全部消失」。
     */
    public List<RemoteServer> listEnabled(Long userId) {
        LambdaQueryWrapper<RemoteServer> wrapper = new LambdaQueryWrapper<>();
        Ownership.owned(wrapper, RemoteServer::getUserId, userId);
        return mapper.selectList(wrapper.eq(RemoteServer::getEnabled, 1).orderByAsc(RemoteServer::getId));
    }

    public RemoteServerVO create(RemoteServerSaveDTO dto, Long userId) {
        RemoteServer server = new RemoteServer();
        // 归属由服务端写入，不接受请求体里的 userId
        server.setUserId(userId);
        server.setName(requireText(dto.getName(), "请输入服务器名称"));
        server.setHost(requireText(dto.getHost(), "请输入主机地址").trim());
        server.setPort(normalizePort(dto.getPort()));
        server.setUsername(requireText(dto.getUsername(), "请输入用户名").trim());
        server.setAuthType(normalizeAuthType(dto.getAuthType()));
        server.setKeyPath(trimToNull(dto.getKeyPath()));
        server.setRemark(trimToNull(dto.getRemark()));
        server.setEnabled(dto.getEnabled() == null || dto.getEnabled() ? 1 : 0);
        server.setPasswordCipher(cryptoService.encrypt(dto.getPassword()));
        validateAuth(server);
        LocalDateTime now = LocalDateTime.now();
        server.setCreatedAt(now);
        server.setUpdatedAt(now);
        mapper.insert(server);
        return RemoteServerVO.of(server);
    }

    /**
     * 局部更新。密码留空表示保持原值；{@code clearPassword=true} 显式清空。
     *
     * <p>连接目标（host/port/username）变更时清空已确认的 host key 指纹：指纹与「哪台机器」绑定，
     * 换了目标还沿用旧指纹等于把校验关掉。
     */
    public RemoteServerVO update(Long id, RemoteServerSaveDTO dto, Long userId) {
        RemoteServer server = require(id, userId);
        boolean targetChanged = false;
        if (StringUtils.hasText(dto.getName())) {
            server.setName(dto.getName().trim());
        }
        if (StringUtils.hasText(dto.getHost())) {
            String host = dto.getHost().trim();
            targetChanged |= !host.equals(server.getHost());
            server.setHost(host);
        }
        if (dto.getPort() != null) {
            int port = normalizePort(dto.getPort());
            targetChanged |= server.getPort() == null || port != server.getPort();
            server.setPort(port);
        }
        if (StringUtils.hasText(dto.getUsername())) {
            String username = dto.getUsername().trim();
            targetChanged |= !username.equals(server.getUsername());
            server.setUsername(username);
        }
        if (StringUtils.hasText(dto.getAuthType())) {
            server.setAuthType(normalizeAuthType(dto.getAuthType()));
        }
        // 「要置空」的列单独收集：updateById 受 MyBatis-Plus 默认的 NOT_NULL 字段策略约束，
        // 生成的 SET 子句里每个字段都包着 <if test="xx != null">，值为 null 的字段会被整段跳过。
        // 于是「清空备注 / 清空私钥路径 / 换目标后清指纹」都会静默失效——库里仍留着旧值，
        // 接口却已经把清空后的 VO 返回给前端，用户看到的是假象。
        // 其中指纹清不掉是安全缺陷：连接目标（host/port/username）已变却沿用旧指纹，
        // 等于把 host key 校验关掉，中间人可直接放行。故这些列改用显式 UPDATE 补写。
        LambdaUpdateWrapper<RemoteServer> clearNulls = new LambdaUpdateWrapper<>();
        boolean needClear = false;
        if (dto.getKeyPath() != null) {
            String keyPath = trimToNull(dto.getKeyPath());
            server.setKeyPath(keyPath);
            if (keyPath == null) {
                clearNulls.set(RemoteServer::getKeyPath, null);
                needClear = true;
            }
        }
        if (dto.getRemark() != null) {
            String remark = trimToNull(dto.getRemark());
            server.setRemark(remark);
            if (remark == null) {
                clearNulls.set(RemoteServer::getRemark, null);
                needClear = true;
            }
        }
        if (dto.getEnabled() != null) {
            server.setEnabled(dto.getEnabled() ? 1 : 0);
        }
        // 语义优先级：本次提交了非空密码就按「改密码」处理，clearPassword 只在不带新密码时生效。
        // 反过来（清除优先）会把「既勾了清除、又填了新密码」这类请求里的新密码静默丢掉，
        // 库里密码被写成空串，紧接着被 validateAuth 判成「密码认证需要填写密码」——
        // 用户明明刚填了密码却被拒，报错还指向一个他已经填过的字段。
        if (StringUtils.hasText(dto.getPassword())) {
            server.setPasswordCipher(cryptoService.encrypt(dto.getPassword()));
        } else if (Boolean.TRUE.equals(dto.getClearPassword())) {
            server.setPasswordCipher("");
        }
        if (targetChanged && StringUtils.hasText(server.getHostKeyFp())) {
            log.info("服务器 {} 的连接目标已变更，已清除 host key 指纹，需重新确认", server.getName());
            server.setHostKeyFp(null);
            clearNulls.set(RemoteServer::getHostKeyFp, null);
            needClear = true;
        }
        validateAuth(server);
        server.setUpdatedAt(LocalDateTime.now());
        mapper.updateById(server);
        if (needClear) {
            // 与上面的 updateById 分开执行而不是合并：合并会让整条 UPDATE 都走字符串列名的
            // 手写 SET，反而更容易漏提字段；两条各管一段，语义更清楚，失败也能定位到是哪一类。
            mapper.update(null, clearNulls.eq(RemoteServer::getId, id));
        }
        return RemoteServerVO.of(server);
    }

    public void delete(Long id, Long userId) {
        require(id, userId);
        mapper.deleteById(id);
    }

    /**
     * 记录用户确认过的 host key 指纹。
     *
     * <p>只在用户明确确认指纹后调用；指纹与连接目标绑定，变更目标会清空（见 {@link #update}）。
     */
    public RemoteServerVO confirmHostKey(Long id, String fingerprint, Long userId) {
        RemoteServer server = require(id, userId);
        String fp = requireText(fingerprint, "缺少 host key 指纹").trim();
        if (!fp.startsWith("SHA256:")) {
            throw new BizException(400, "host key 指纹格式应为 SHA256:xxx");
        }
        server.setHostKeyFp(fp);
        server.setUpdatedAt(LocalDateTime.now());
        mapper.updateById(server);
        log.info("服务器 {}（{}）已确认 host key 指纹", server.getName(), server.getHost());
        return RemoteServerVO.of(server);
    }

    /**
     * 取一条属于该用户的服务器；不属于时抛 404（不是 403 —— 那会泄漏存在性）。
     *
     * <p>设置页的所有读写入口都必须用这个重载；只有内部链路
     * （已经通过会话归属校验的 ssh 工具）才用无参版本。
     */
    public RemoteServer require(Long id, Long userId) {
        RemoteServer server = require(id);
        Ownership.assertOwned(server.getUserId(), userId, "服务器不存在: " + id);
        return server;
    }

    /**
     * 取实体（内部用；含密文字段，<b>不得</b>直接序列化返回给前端）。
     *
     * <p><b>不做归属校验</b>：调用方必须自己已确认「这个 serverId 属于当前会话的归属人」。
     * 设置页入口请用 {@link #require(Long, Long)}。
     */
    public RemoteServer require(Long id) {
        if (id == null) {
            throw new BizException(400, "缺少服务器 id");
        }
        RemoteServer server = mapper.selectById(id);
        if (server == null) {
            throw new BizException(404, "服务器不存在: " + id);
        }
        return server;
    }

    /**
     * 解密后的明文密码：<b>仅供 SSH 连接层在内存中使用</b>。
     *
     * <p>不要在日志、异常信息、审计记录或任何 VO 中输出其返回值。
     */
    public String passwordOf(RemoteServer server) {
        return cryptoService.decrypt(server.getPasswordCipher());
    }

    /** 会话可用的服务器名（未启用或已删除时返回 null），用于提示与审计快照。 */
    public String nameOf(Long serverId) {
        if (serverId == null) {
            return null;
        }
        RemoteServer server = mapper.selectById(serverId);
        return server == null ? null : server.getName();
    }

    /**
     * 批量取「服务器 id → 名称」映射（列表接口用，避免逐行 selectById 的 N+1）。
     *
     * <p>查不到或已被删除的 id 不会出现在 Map 里，调用方按 null 处理即可。
     */
    public java.util.Map<Long, String> namesOf(java.util.Collection<Long> serverIds) {
        java.util.Map<Long, String> out = new java.util.HashMap<>();
        if (serverIds == null || serverIds.isEmpty()) {
            return out;
        }
        java.util.List<Long> ids =
                serverIds.stream().filter(java.util.Objects::nonNull).distinct().toList();
        if (ids.isEmpty()) {
            return out;
        }
        try {
            for (RemoteServer server : mapper.selectBatchIds(ids)) {
                if (server.getId() != null && server.getName() != null) {
                    out.put(server.getId(), server.getName());
                }
            }
        } catch (Exception e) {
            // 列表展示只是附带信息：查不到就让名称为空，不能让整个列表接口失败
            log.debug("批量读取服务器名称失败: {}", e.getMessage());
        }
        return out;
    }

    private void validateAuth(RemoteServer server) {
        if (AUTH_KEY.equals(server.getAuthType())) {
            if (!StringUtils.hasText(server.getKeyPath())) {
                throw new BizException(400, "私钥认证需要填写私钥文件路径");
            }
            return;
        }
        if (!StringUtils.hasText(server.getPasswordCipher())) {
            throw new BizException(400, "密码认证需要填写密码");
        }
    }

    private String normalizeAuthType(String value) {
        if (!StringUtils.hasText(value)) {
            return AUTH_PASSWORD;
        }
        String type = value.trim().toLowerCase();
        if (!AUTH_PASSWORD.equals(type) && !AUTH_KEY.equals(type)) {
            throw new BizException(400, "认证方式只能是 password 或 key");
        }
        return type;
    }

    private int normalizePort(Integer port) {
        if (port == null) {
            return 22;
        }
        if (port < 1 || port > 65535) {
            throw new BizException(400, "端口应在 1-65535 之间");
        }
        return port;
    }

    private String trimToNull(String value) {
        return StringUtils.hasText(value) ? value.trim() : null;
    }

    private String requireText(String value, String message) {
        if (!StringUtils.hasText(value)) {
            throw new BizException(400, message);
        }
        return value;
    }
}
