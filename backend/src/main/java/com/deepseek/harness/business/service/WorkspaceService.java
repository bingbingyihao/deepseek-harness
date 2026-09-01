package com.deepseek.harness.business.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.deepseek.harness.business.dao.WorkspaceMapper;
import com.deepseek.harness.business.pojo.entity.Workspace;
import com.deepseek.harness.business.pojo.vo.WorkspaceVO;
import java.util.List;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

/** 工作区服务。 */
@Service
@RequiredArgsConstructor
public class WorkspaceService {

    private final WorkspaceMapper workspaceMapper;

    /** 工作区列表（按创建顺序）。 */
    public List<WorkspaceVO> list() {
        return workspaceMapper.selectList(new LambdaQueryWrapper<Workspace>().orderByAsc(Workspace::getId)).stream()
                .map(w -> new WorkspaceVO(w.getId(), w.getName(), w.getActive()))
                .toList();
    }
}
