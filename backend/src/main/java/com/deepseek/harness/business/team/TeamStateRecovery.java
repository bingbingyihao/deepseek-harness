package com.deepseek.harness.business.team;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.deepseek.harness.business.dao.TeamGroupMapper;
import com.deepseek.harness.business.dao.TeamMemberMapper;
import com.deepseek.harness.business.dao.TeamTaskMapper;
import com.deepseek.harness.business.pojo.entity.TeamGroup;
import com.deepseek.harness.business.pojo.entity.TeamMember;
import com.deepseek.harness.business.pojo.entity.TeamMessage;
import com.deepseek.harness.business.pojo.entity.TeamTask;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

/**
 * 服务重启后的僵尸状态清理。
 *
 * <p><b>为什么必须有这一步</b>：调度过程中「谁在干活」有两处记录——内存里的
 * {@code TeamCoordinator.runningGroups} / 成员状态，以及库里的 {@code team_task.status=running}。
 * 进程一旦重启（容器滚动更新、OOM、用户 ctrl+c），内存那份直接消失，库里那份却还在。
 *
 * <p>后果不是「进度丢了」这么轻：组长下一轮决策会把这份脏状态读进上下文，
 * 看到「某某正在做 A、某某正在做 B」就认为这些活还在推进，于是不再派活、直接等结果；
 * 而实际上没有任何线程在跑。用户看到的是任务卡在「正在做」、成员头像一直是工作中、
 * 组长一轮轮地「等待中」——既不产出也不报错，只能靠手工重开一个群绕过去。
 *
 * <p><b>为什么标 failed 而不是 cancelled</b>：{@code cancelled} 的语义是「用户主动停止」，
 * 用户没做这件事；标 {@code failed} 并写明原因，组长复盘时会据此重新派活，
 * 用户也能看到「上一次是被重启打断的」，而不是误以为自己按了停止。
 *
 * <p>本类只做「把不可能再推进的状态收敛到确定状态」这一件事，不尝试恢复未完成的调度
 * （那需要重建模型上下文与线程，得不偿失）。清理完给受影响群发一条系统消息，
 * 让用户知道为什么刚才的任务变成了失败。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class TeamStateRecovery {

    /** 任务失败原因：重启打断，没有产出。 */
    static final String INTERRUPT_REASON = "服务重启导致本次执行中断（没有产出，可让组长重新安排）";

    /** 落进群里的提示文案。 */
    static final String NOTICE_TEXT = "服务重启过，上一次正在进行的任务已中断（标记为失败）。" + "如果还需要继续，把要求再说一遍即可，我会重新安排。";

    private final TeamTaskMapper taskMapper;
    private final TeamMemberMapper memberMapper;
    private final TeamGroupMapper groupMapper;
    private final TeamMessageService messageService;
    private final TeamEventHub eventHub;

    /**
     * 启动完成后扫一遍残留状态。
     *
     * <p>用 {@link ApplicationReadyEvent} 而不是 {@code @PostConstruct}：那时 Bean 刚装配完，
     * Mapper 的 SqlSession 与数据源虽然可用，但整个应用还没就绪，数据库连接也可能在初始化中抖动；
     * 等应用就绪再扫，失败概率更低，而且此时前端还没开始连，不会出现「清了两次」的观感。
     *
     * <p>整个方法自己兜住异常：这一步是「锦上添花」的修复，绝不能因为清理失败让应用起不来。
     */
    @EventListener(ApplicationReadyEvent.class)
    public void recoverOnStartup() {
        try {
            List<TeamTask> staleTasks = taskMapper.selectList(
                    new LambdaQueryWrapper<TeamTask>().eq(TeamTask::getStatus, TeamTask.STATUS_RUNNING));
            List<TeamMember> staleMembers = memberMapper.selectList(
                    new LambdaQueryWrapper<TeamMember>().eq(TeamMember::getStatus, TeamGroupService.MEMBER_WORKING));
            if (staleTasks.isEmpty() && staleMembers.isEmpty()) {
                return;
            }
            log.warn("[团队] 检测到上次运行残留的状态：{} 个执行中任务、{} 个工作中成员，正在收敛为确定状态（服务重启打断）", staleTasks.size(), staleMembers.size());
            // 记录受影响群：只有真正被清理过的群才发提示，没被波及的群不该收到噪音
            Map<Long, Boolean> affectedGroups = new LinkedHashMap<>();
            int failed = failStaleTasks(staleTasks, affectedGroups);
            int idled = idleStaleMembers(staleMembers, affectedGroups);
            notifyAffectedGroups(affectedGroups);
            log.warn("[团队] 重启收敛完成：{} 个任务已标记失败、{} 个成员已复位为空闲，影响 {} 个群", failed, idled, affectedGroups.size());
        } catch (Exception e) {
            // 清理失败不影响启动：最坏情况是维持清理前的样子（与改造前行为一致）
            log.error("[团队] 启动时的残留状态清理失败（不影响启动）: {}", e.getMessage(), e);
        }
    }

    /** 把执行中的任务标记为失败；返回实际更新条数。 */
    private int failStaleTasks(List<TeamTask> tasks, Map<Long, Boolean> affectedGroups) {
        int count = 0;
        LocalDateTime now = LocalDateTime.now();
        for (TeamTask task : tasks) {
            try {
                task.setStatus(TeamTask.STATUS_FAILED);
                task.setError(INTERRUPT_REASON);
                // 没有真实完成时间可借：用「现在」比留空更好，前端按它算「多久之前」
                task.setFinishedAt(now);
                taskMapper.updateById(task);
                count++;
                if (task.getGroupId() != null) {
                    affectedGroups.put(task.getGroupId(), Boolean.TRUE);
                }
            } catch (Exception e) {
                log.warn("[团队] 任务 {} 的重启收敛失败: {}", task.getId(), e.getMessage());
            }
        }
        return count;
    }

    /** 把工作中的应用成员复位为空闲；返回实际更新条数。 */
    private int idleStaleMembers(List<TeamMember> members, Map<Long, Boolean> affectedGroups) {
        int count = 0;
        for (TeamMember member : members) {
            try {
                member.setStatus(TeamGroupService.MEMBER_IDLE);
                memberMapper.updateById(member);
                count++;
                if (member.getGroupId() != null) {
                    affectedGroups.put(member.getGroupId(), Boolean.TRUE);
                }
            } catch (Exception e) {
                log.warn("[团队] 成员 {} 的重启复位失败: {}", member.getRoleKey(), e.getMessage());
            }
        }
        return count;
    }

    /**
     * 给受影响的群各发一条系统消息 + 一个「本轮已结束」事件。
     *
     * <p>发消息是为了「留痕」：用户过几天回头看这个群，能知道那批活为什么是失败态；
     * 发 {@code done} 是为了「当场可见」：正开着页面的用户不必刷新，进度条就从卡住变成结束。
     * 这里刻意复用 {@code done}（而不是自定义一个事件名）：前端对它的处理正是
     * 「停止转圈 + 清空工作中成员 + 重新拉一遍列表」，与本场景要的效果完全一致；
     * 新增事件名只会多一处需要维护的分支。
     *
     * <p>两项任一失败都不影响另一项，也不影响整体清理结果。
     */
    private void notifyAffectedGroups(Map<Long, Boolean> affectedGroups) {
        for (Long groupId : affectedGroups.keySet()) {
            try {
                TeamGroup group = groupMapper.selectById(groupId);
                if (group == null) {
                    continue;
                }
                // 已封存的群不再打扰：封存意味着用户认为这个项目结束了
                if (TeamGroupService.STATUS_ARCHIVED.equals(group.getStatus())) {
                    continue;
                }
                try {
                    TeamMessage notice = messageService.saveSystem(groupId, NOTICE_TEXT);
                    eventHub.publish(groupId, "message", messageService.toView(notice));
                } catch (Exception e) {
                    // 落库失败也要让在线用户看到提示，退化成只有事件
                    log.warn("[团队] 群 {} 的重启提示未能落库: {}", groupId, e.getMessage());
                    eventHub.publish(groupId, "notice", Map.of("message", NOTICE_TEXT));
                }
                eventHub.publish(groupId, "done", Map.of("running", false));
                // 回放日志属于「上一轮的过程」，清理后避免下次接入时把旧过程当成正在发生
                eventHub.clearBacklog(groupId);
            } catch (Exception e) {
                log.warn("[团队] 给群 {} 发送重启提示失败: {}", groupId, e.getMessage());
            }
        }
    }
}
