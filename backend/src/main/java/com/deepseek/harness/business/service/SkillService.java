package com.deepseek.harness.business.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.deepseek.harness.business.dao.SkillMapper;
import com.deepseek.harness.business.pojo.entity.Skill;
import com.deepseek.harness.common.BizException;
import java.util.List;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

/** 技能服务（设置-Skill：启用后指令随系统提示注入对话）。 */
@Service
@RequiredArgsConstructor
public class SkillService {

    private final SkillMapper mapper;

    public List<Skill> list() {
        return mapper.selectList(new LambdaQueryWrapper<Skill>().orderByAsc(Skill::getId));
    }

    /** 启用的技能（对话运行时注入）。 */
    public List<Skill> listEnabled() {
        return mapper.selectList(
                new LambdaQueryWrapper<Skill>().eq(Skill::getEnabled, 1).orderByAsc(Skill::getId));
    }

    public Skill create(Skill skill) {
        validate(skill);
        if (skill.getEnabled() == null) skill.setEnabled(0);
        mapper.insert(skill);
        return skill;
    }

    public Skill update(Long id, Skill patch) {
        Skill skill = require(id);
        if (patch.getName() != null) skill.setName(patch.getName());
        if (patch.getDescription() != null) skill.setDescription(patch.getDescription());
        if (patch.getInstruction() != null) skill.setInstruction(patch.getInstruction());
        if (patch.getEnabled() != null) skill.setEnabled(patch.getEnabled());
        validate(skill);
        mapper.updateById(skill);
        return skill;
    }

    public void delete(Long id) {
        require(id);
        mapper.deleteById(id);
    }

    private Skill require(Long id) {
        if (id == null) {
            throw new BizException(400, "缺少技能 id");
        }
        Skill skill = mapper.selectById(id);
        if (skill == null) {
            throw new BizException(404, "技能不存在: " + id);
        }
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
