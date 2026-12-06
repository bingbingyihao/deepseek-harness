package com.deepseek.harness.business.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.deepseek.harness.business.dao.WorkspaceMapper;
import com.deepseek.harness.business.pojo.dto.UpdateWorkspaceDTO;
import com.deepseek.harness.business.pojo.entity.Workspace;
import com.deepseek.harness.business.pojo.vo.WorkspaceVO;
import com.deepseek.harness.common.BizException;
import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.stream.Stream;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

/** 工作区服务。 */
@Service
@RequiredArgsConstructor
public class WorkspaceService {

    private final WorkspaceMapper workspaceMapper;
    private final com.deepseek.harness.business.dao.TeamMemberMapper teamMemberMapper;
    private final TempSessionService tempSessionService;
    /**
     * 工作区列表（按创建顺序）。
     *
     * <p><b>不包含项目群的角色沙箱</b>：建群会给每个角色各建一个沙箱目录，并各自落一条工作区记录。
     * 侧栏的会话分组是「遍历本列表」渲染的，若不过滤，每建一个群就会多出十几个空分组头
     * （同名、下面写着「暂无会话」），与「项目群」栏目里的角色会话完全重复。
     *
     * <p>这些沙箱仍然照常工作：角色 agent 的会话仍绑定它们，文件/命令类工具仍以它们为根，
     * 只是不出现在「用户可选的工作区」清单里。
     */
    public List<WorkspaceVO> list(Long userId) {
        LambdaQueryWrapper<Workspace> wrapper = new LambdaQueryWrapper<>();
        Ownership.mine(wrapper, Workspace::getUserId, userId);
        wrapper.orderByAsc(Workspace::getId);
        List<Long> sandboxIds = teamMemberMapper.selectAllTeamWorkspaceIds();
        if (sandboxIds != null && !sandboxIds.isEmpty()) {
            wrapper.notIn(Workspace::getId, sandboxIds);
        }
        return workspaceMapper.selectList(wrapper).stream().map(this::toVO).toList();
    }

    /** 工作区详情。 */
    public WorkspaceVO get(Long id, Long userId) {
        return toVO(require(id, userId));
    }

    /** 新建工作区（名称必填，根目录路径可空）。 */
    public WorkspaceVO create(String name, String path, Long userId) {
        Workspace workspace = new Workspace();
        workspace.setUserId(userId);
        workspace.setName(name.trim());
        workspace.setPath(path == null || path.isBlank() ? null : path.trim());
        workspace.setCreatedAt(LocalDateTime.now());
        workspaceMapper.insert(workspace);
        return toVO(workspace);
    }

    /**
     * 按根目录路径查找工作区，不存在则自动创建（名称取目录名）。
     *
     * <p>新会话选择文件夹时调用：同一文件夹只对应一个工作区，多个会话可共享；
     * 工作区由会话承载，删除其最后一个会话时会被清理（见 SessionService.delete）。
     */
    public Workspace findOrCreateByPath(String path, Long userId) {
        if (path == null || path.isBlank()) {
            throw new BizException(400, "请选择工作区文件夹");
        }
        Path base;
        try {
            base = Path.of(path.trim()).toAbsolutePath().normalize();
        } catch (Exception e) {
            throw new BizException(400, "无效的路径: " + path);
        }
        if (!Files.isDirectory(base)) {
            throw new BizException(400, "目录不存在或不可访问: " + base);
        }
        String absolute = base.toString();
        // 复用条件必须带上 user_id：否则 A 建过某个目录后，B 会「复用」A 的那条工作区记录，
        // 之后 A 删掉它会把 B 的会话一起打断。同一路径在两个用户下是两条独立记录。
        LambdaQueryWrapper<Workspace> query = new LambdaQueryWrapper<Workspace>().eq(Workspace::getPath, absolute);
        Ownership.mine(query, Workspace::getUserId, userId);
        Workspace existing = workspaceMapper.selectOne(query);
        if (existing != null) {
            return existing;
        }
        Workspace workspace = new Workspace();
        workspace.setUserId(userId);
        workspace.setName(baseName(base.getFileName()));
        workspace.setPath(absolute);
        workspace.setCreatedAt(LocalDateTime.now());
        workspaceMapper.insert(workspace);
        return workspace;
    }

    /** 取路径末尾目录名（用于工作区自动命名）。 */
    private String baseName(Path fileName) {
        return fileName == null ? "workspace" : fileName.toString();
    }

    /**
     * 目录浏览（供前端文件夹选择器逐层导航）。
     *
     * <p>层级模型：最顶层是"文件系统根"虚拟视图（Windows 盘符 / Unix 的 /），path 缺省或为空时
     * 返回该视图；进入盘符根（如 C:\）后返回其子目录，parent 为空串表示上一级是根视图；
     * 一般目录的 parent 是其上级路径。parent 为 null 仅出现在根视图，表示已无可再上。
     */
    public Map<String, Object> browse(String path) {
        String raw = path == null ? "" : path.trim();
        if (raw.isEmpty()) {
            Map<String, Object> root = new HashMap<>();
            root.put("path", "");
            root.put("parent", null);
            root.put("dirs", List.of());
            root.put("drives", listRoots());
            return root;
        }

        Path base;
        try {
            base = Path.of(raw).toAbsolutePath().normalize();
        } catch (Exception e) {
            throw new BizException(400, "无效的路径: " + path);
        }
        if (!Files.isDirectory(base)) {
            throw new BizException(400, "目录不存在或不可访问: " + base);
        }

        List<String> dirs = new ArrayList<>();
        try (Stream<Path> stream = Files.list(base)) {
            stream.filter(Files::isDirectory)
                    .sorted(Comparator.comparing(p -> p.getFileName().toString().toLowerCase(Locale.ROOT)))
                    .forEach(p -> dirs.add(p.toString()));
        } catch (IOException e) {
            throw new BizException(500, "读取目录失败: " + e.getMessage());
        }

        Path parent = base.getParent();
        Map<String, Object> result = new HashMap<>();
        result.put("path", base.toString());
        result.put("parent", parent == null ? "" : parent.toString());
        result.put("dirs", dirs);
        result.put("drives", List.of());
        return result;
    }

    /** 文件系统根列表（Windows 为盘符，Unix 为 /）。 */
    private List<String> listRoots() {
        return java.util.Arrays.stream(File.listRoots())
                .map(File::toPath)
                .map(Path::toString)
                .toList();
    }

    /** 更新工作区（名称 / 根目录路径）。 */
    public WorkspaceVO update(Long id, UpdateWorkspaceDTO dto, Long userId) {
        Workspace workspace = require(id, userId);
        if (dto.getName() != null && !dto.getName().isBlank()) {
            workspace.setName(dto.getName().trim());
        }
        // path 传空字符串表示清空，传 null 表示不修改
        if (dto.getPath() != null) {
            String path = dto.getPath().isBlank() ? null : dto.getPath().trim();
            workspace.setPath(path);
            if (path == null) {
                // 清空必须显式 SET NULL：updateById 受 NOT_NULL 字段策略约束，会跳过值为 null 的
                // 字段，于是「清空目录」实际什么都没改，工作区仍旧指向原路径（文件类工具继续在那
                // 个目录里读写用户以为已经解绑的项目）。故这条走显式 UPDATE 补写。
                workspaceMapper.update(
                        null,
                        new LambdaUpdateWrapper<Workspace>()
                                .eq(Workspace::getId, id)
                                .set(Workspace::getPath, null)
                                .set(Workspace::getName, workspace.getName()));
                return toVO(workspace);
            }
        }
        workspaceMapper.updateById(workspace);
        return toVO(workspace);
    }

    /** 读取工作区实体；不存在时抛出 404。 */
    /**
     * 取一条属于该用户的工作区；不属于时抛 404（不是 403）。
     *
     * <p>设置页入口用它；内部链路（如按会话已解析出的 workspaceId）用无参版本。
     */
    public Workspace require(Long id, Long userId) {
        Workspace workspace = require(id);
        Ownership.assertOwned(workspace.getUserId(), userId, "工作区不存在");
        return workspace;
    }

    /** 取实体（不做归属校验；调用方须自行确认归属，见 {@link #require(Long, Long)}）。 */
    public Workspace require(Long id) {
        Workspace workspace = workspaceMapper.selectById(id);
        if (workspace == null) {
            throw new BizException(404, "工作区不存在");
        }
        return workspace;
    }

    /**
     * 删除工作区记录（不存在或删除失败都不抛异常）。
     *
     * <p>用于清理「随宿主一起消亡」的工作区：如团队协作里某个角色的沙箱工作区。
     * 这类清理是收尾动作，失败最坏只留一条孤儿记录，不该让删除流程整体失败。
     *
     * <p><b>只删数据库记录，不删磁盘目录</b>：目录由调用方按路径校验后统一清理，
     * 避免「记录删了目录还在」，更避免删错目录。
     */
    public void deleteWorkspaceQuietly(Long id) {
        if (id == null) {
            return;
        }
        try {
            workspaceMapper.deleteById(id);
        } catch (Exception e) {
            org.slf4j.LoggerFactory.getLogger(WorkspaceService.class).warn("清理工作区记录 {} 失败: {}", id, e.getMessage());
        }
    }

    private WorkspaceVO toVO(Workspace w) {
        String path = w.getPath();
        String name = w.getName();
        // 临时工作区的目录名必须是会话 uuid（删除时的安全判据只认它），
        // 直接拿目录名当展示名就会在侧栏留下一串 uuid —— 这里统一改写成可读名。
        // 早期版本已经落库的 uuid 名同样改写：不改写就只能对着 uuid 看。
        boolean temp = tempSessionService.isTempPath(path);
        if (temp) {
            String readable = tempSessionService.readableName(path);
            if (readable != null) {
                name = readable;
            }
        } else if (tempSessionService.nameLooksLikeUuid(name)) {
            // 名是 uuid 但路径已不在临时目录（用户把目录移走了）：仍是历史遗留的自动命名
            String readable = tempSessionService.readableName(path);
            if (readable != null) {
                name = readable;
            }
        }
        return new WorkspaceVO(w.getId(), name, path, temp);
    }
}
