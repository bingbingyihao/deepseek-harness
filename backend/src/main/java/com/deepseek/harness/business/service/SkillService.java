package com.deepseek.harness.business.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.deepseek.harness.business.dao.SkillMapper;
import com.deepseek.harness.business.pojo.entity.Skill;
import com.deepseek.harness.common.BizException;
import java.util.List;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

/**
 * 技能服务（设置-Skill：启用后指令随系统提示注入对话）。
 *
 * <p><b>按用户隔离</b>（见 docs/design/user-isolation/）：
 * 技能会注入到系统提示里，别人的技能污染你的对话不仅奇怪，还可能改变模型行为。
 * 因此列表、改、删全部限定在「自己的」范围内。
 *
 * <p>{@code userId == null} 表示内部链路（不过滤）。
 */
@Service
@RequiredArgsConstructor
public class SkillService {

    private final SkillMapper mapper;

    /** 我的技能列表（不含历史全局行 —— 设置页只该看到自己配的）。 */
    public List<Skill> list(Long userId) {
        LambdaQueryWrapper<Skill> wrapper = new LambdaQueryWrapper<>();
        Ownership.mine(wrapper, Skill::getUserId, userId);
        return mapper.selectList(wrapper.orderByAsc(Skill::getId));
    }

    /**
     * 对话运行时注入的技能：{@code 我的 OR 历史全局}。
     *
     * <p>用 {@link Ownership#owned} 而不是 {@code mine}：
     * 升级前的技能是全局的（user_id 为 NULL），若严格按 user_id 过滤，
     * 老用户升级后会发现「技能全没了」。
     */
    public List<Skill> listEnabled(Long userId) {
        LambdaQueryWrapper<Skill> wrapper = new LambdaQueryWrapper<>();
        Ownership.owned(wrapper, Skill::getUserId, userId);
        return mapper.selectList(wrapper.eq(Skill::getEnabled, 1).orderByAsc(Skill::getId));
    }

    /**
     * 按 id 批量取技能，<b>不带任何归属过滤</b>。
     *
     * <p>这是给 {@code AgentService} 用的：它需要先看到「这些 id 分别属于谁」，
     * 才能判断哪些能用、哪些要拒绝。若这里先按 user_id 过滤，
     * 调用方就分不清「技能不存在」与「是别人的技能」——两者的错误文案应当不同。
     *
     * <p><b>调用方必须自己做归属校验</b>。当前唯一调用点
     * （{@code AgentService#assertSkillsUsable} / {@code #resolveSkills}）都做了。
     * 方法名刻意不叫 {@code listMine} 之类，避免被误当成「已经隔离好了」的查询。
     */
    public List<Skill> listByIds(java.util.Collection<Long> ids) {
        if (ids == null || ids.isEmpty()) {
            return List.of();
        }
        return mapper.selectBatchIds(ids);
    }

    public Skill create(Skill skill, Long userId) {
        validate(skill);
        if (skill.getEnabled() == null) skill.setEnabled(0);
        // 归属由服务端写入，不接受请求体里的 userId（否则可以伪造归属）
        skill.setUserId(userId);
        mapper.insert(skill);
        return skill;
    }

    public Skill update(Long id, Skill patch, Long userId) {
        Skill skill = require(id, userId);
        if (patch.getName() != null) skill.setName(patch.getName());
        if (patch.getDescription() != null) skill.setDescription(patch.getDescription());
        if (patch.getInstruction() != null) skill.setInstruction(patch.getInstruction());
        if (patch.getEnabled() != null) skill.setEnabled(patch.getEnabled());
        validate(skill);
        mapper.updateById(skill);
        return skill;
    }

    public void delete(Long id, Long userId) {
        require(id, userId);
        mapper.deleteById(id);
    }

    /**
     * 取一条属于该用户的技能。
     *
     * <p>不属于自己时抛 404（不是 403）—— 403 会泄漏「这条存在」。
     */
    public Skill require(Long id, Long userId) {
        if (id == null) {
            throw new BizException(400, "缺少技能 id");
        }
        Skill skill = mapper.selectById(id);
        if (skill == null) {
            throw new BizException(404, "技能不存在: " + id);
        }
        Ownership.assertOwned(skill.getUserId(), userId, "技能不存在: " + id);
        return skill;
    }

    private void validate(Skill skill) {
        if (skill.getName() == null || skill.getName().isBlank()) {
            throw new BizException(400, "请输入技能名称");
        }
        if (skill.getInstruction() == null || skill.getInstruction().isBlank()) {
            throw new BizException(400, "技能指令(instruction)不能为空");
        }
    }
}
