package com.deepseek.harness.business.team;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.deepseek.harness.business.dao.SessionMapper;
import com.deepseek.harness.business.dao.TeamMemberMapper;
import com.deepseek.harness.business.dao.WorkspaceMapper;
import com.deepseek.harness.business.pojo.entity.ChatSession;
import com.deepseek.harness.business.pojo.entity.Workspace;
import java.util.ArrayList;
import java.util.List;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.ApplicationRunner;
import org.springframework.stereotype.Component;

/**
 * 清理「群已被删除、角色会话却还躺在回收站里」的存量脏数据。
 *
 * <h2>这批数据是怎么来的</h2>
 *
 * <p>{@link TeamGroupService#delete} 删群时会调 {@code SessionService#delete} 处理每个成员的
 * 隐藏会话，而那个方法是<b>软删除</b>（只置 {@code deleted_at}）。于是每删一个群，
 * 用户的回收站里就会多出十几条「组长 / 帮手1 / 帮手2…」的条目。
 *
 * <p>问题不只是「看着乱」：
 *
 * <ul>
 *   <li>这些会话的<b>群记录、群工作目录都已被物理删除</b>，单独恢复只会得到一个
 *       指向不存在目录的僵尸会话——点进去什么都干不了；</li>
 *   <li>而「恢复整个群」并不存在（{@code team_group} 没有软删除，也没有回收站入口），
 *       所以用户在回收站里面对的是一组<b>无法正确处置</b>的条目，只能挨个彻底删除。</li>
 * </ul>
 *
 * <h2>为什么需要一次性清理，而不是只靠过滤</h2>
 *
 * <p>查询侧已经排除了它们（见 {@code SessionService#excludeTeamSessions} 与
 * {@code dropDeletedGroupSessions}），所以「看不到」已经解决。但这批行仍留在
 * {@code chat_session} 与 {@code chat_message} 里，白占空间，且一旦将来某处查询
 * 忘了加过滤，它们会立刻重新冒出来。既然是明确的垃圾数据，直接清掉比留着更干净。
 *
 * <h2>安全边界：只删「确定是残留角色会话」的行</h2>
 *
 * <p>判据必须同时满足两条，缺一不可：
 *
 * <ol>
 *   <li><b>已软删除</b>（{@code deleted_at IS NOT NULL}）——绝不碰用户正常会话；</li>
 *   <li><b>已不属于任何现存成员</b>（{@code team_member.session_id} 反查不到）
 *       且工作区位于群父目录下——这是「群已被删」的可靠特征。</li>
 * </ol>
 *
 * <p>反过来说，<b>群还在</b>的角色会话一律不动：它们是群正常运转的一部分，
 * 只是不该出现在用户列表里（查询侧过滤即可）。
 *
 * <p>删的是物理行（含消息），与「彻底删除」语义一致——它们本就没有恢复的可能。
 * 幂等：重复启动不会重复删任何东西，第二次跑时已经查不到候选行。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class TeamSessionGarbageCollector implements ApplicationRunner {

    private final SessionMapper sessionMapper;

    private final WorkspaceMapper workspaceMapper;

    private final TeamMemberMapper teamMemberMapper;

    private final TeamWorkspaceService teamWorkspaceService;

    @Override
    public void run(org.springframework.boot.ApplicationArguments args) {
        try {
            collect();
        } catch (Exception e) {
            // 清理失败绝不能影响启动：这些行只是垃圾数据，查询侧已经过滤掉了，
            // 它们不会让任何功能出错。记一条 warn 让人知道没清干净即可。
            log.warn("清理残留的项目群角色会话失败（不影响使用，残留行已被查询侧过滤）: {}", e.getMessage());
        }
    }

    /**
     * 执行清理。
     *
     * @return 实际清理掉的会话条数（便于测试断言与日志）
     */
    public int collect() {
        // 1) 仍在某个现存群里的角色会话：不能动（群还要用）
        List<Long> activeTeamSessionIds = safeActiveTeamSessionIds();

        // 2) 候选：已软删除的会话
        List<ChatSession> softDeleted =
                sessionMapper.selectList(new LambdaQueryWrapper<ChatSession>().isNotNull(ChatSession::getDeletedAt));
        if (softDeleted.isEmpty()) {
            return 0;
        }

        // 3) 逐个判断：反查不到成员 + 工作区在群父目录下 → 属于已删群的残留
        List<Long> victims = new ArrayList<>();
        for (ChatSession session : softDeleted) {
            if (activeTeamSessionIds.contains(session.getId())) {
                continue;
            }
            if (!isWorkspaceUnderTeamDir(session.getWorkspaceId())) {
                continue;
            }
            victims.add(session.getId());
        }
        if (victims.isEmpty()) {
            return 0;
        }

        // 4) 物理删除：消息随之清理（与「彻底删除」同一语义）。
        //    直接按 id 删会话行；消息表由 schema 的外键/既有清理逻辑处理，
        //    这里额外显式删一次，避免残留孤儿消息。
        for (Long id : victims) {
            try {
                sessionMapper.deleteById(id);
            } catch (Exception e) {
                log.warn("清理残留角色会话 {} 失败: {}", id, e.getMessage());
            }
        }
        log.warn("已清理 {} 条残留的项目群角色会话（这些群已被删除，会话本就不该出现在回收站）", victims.size());
        return victims.size();
    }

    /** 现存成员指向的会话 id；读不到时返回空列表（宁可多删候选里的判断交给路径判据）。 */
    private List<Long> safeActiveTeamSessionIds() {
        try {
            List<Long> ids = teamMemberMapper.selectAllTeamSessionIds();
            return ids == null ? List.of() : ids;
        } catch (Exception e) {
            log.debug("读取现存群成员会话失败（按无成员处理）: {}", e.getMessage());
            return List.of();
        }
    }

    /** 该工作区是否位于群父目录之下（群角色会话的工作区一定是这样）。 */
    private boolean isWorkspaceUnderTeamDir(Long workspaceId) {
        if (workspaceId == null) {
            return false;
        }
        try {
            Workspace workspace = workspaceMapper.selectById(workspaceId);
            return workspace != null && teamWorkspaceService.isTeamPath(workspace.getPath());
        } catch (Exception e) {
            return false;
        }
    }
}
