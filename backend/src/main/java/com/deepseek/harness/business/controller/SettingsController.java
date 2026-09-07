package com.deepseek.harness.business.controller;

import com.deepseek.harness.business.pojo.dto.ObjectStorageSaveDTO;
import com.deepseek.harness.business.pojo.dto.ProviderSaveDTO;
import com.deepseek.harness.business.pojo.entity.McpServer;
import com.deepseek.harness.business.pojo.entity.Skill;
import com.deepseek.harness.business.pojo.vo.McpServerVO;
import com.deepseek.harness.business.pojo.vo.ObjectStorageVO;
import com.deepseek.harness.business.pojo.vo.ProviderVO;
import com.deepseek.harness.business.service.McpServerService;
import com.deepseek.harness.business.service.ObjectStorageService;
import com.deepseek.harness.business.service.ProviderService;
import com.deepseek.harness.business.service.SkillService;
import com.deepseek.harness.common.ApiResult;
import java.util.List;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 设置中心 REST API（模型提供商 / MCP Server / 技能 / 对象存储）。
 *
 * <p>设置弹窗（前端右上角设置按钮）的数据源。
 */
@RestController
@RequestMapping("/api/v1/settings")
@RequiredArgsConstructor
@Slf4j
public class SettingsController {

    private final ProviderService providerService;
    private final McpServerService mcpServerService;
    private final SkillService skillService;
    private final ObjectStorageService objectStorageService;

    // ---- 模型提供商 ----

    /** 内置模型提供商预设列表。 */
    @GetMapping("/providers/presets")
    public ApiResult<List<Map<String, Object>>> presets() {
        return ApiResult.ok(providerService.presets());
    }

    @GetMapping("/providers")
    public ApiResult<List<ProviderVO>> providers() {
        return ApiResult.ok(providerService.list());
    }

    @PostMapping("/providers")
    public ApiResult<ProviderVO> createProvider(@RequestBody ProviderSaveDTO dto) {
        return ApiResult.ok(providerService.create(dto));
    }

    @PatchMapping("/providers/{id}")
    public ApiResult<ProviderVO> updateProvider(@PathVariable Long id, @RequestBody ProviderSaveDTO dto) {
        return ApiResult.ok(providerService.update(id, dto));
    }

    @DeleteMapping("/providers/{id}")
    public ApiResult<Void> deleteProvider(@PathVariable Long id) {
        providerService.delete(id);
        return ApiResult.ok();
    }

    /** 设为当前对话生效提供商。 */
    @PostMapping("/providers/{id}/activate")
    public ApiResult<ProviderVO> activateProvider(@PathVariable Long id) {
        return ApiResult.ok(providerService.activate(id));
    }

    // ---- MCP Server ----

    @GetMapping("/mcp-servers")
    public ApiResult<List<McpServerVO>> mcpServers() {
        return ApiResult.ok(mcpServerService.list());
    }

    @PostMapping("/mcp-servers")
    public ApiResult<McpServerVO> createMcpServer(@RequestBody McpServer server) {
        return ApiResult.ok(mcpServerService.create(server));
    }

    @PatchMapping("/mcp-servers/{id}")
    public ApiResult<McpServerVO> updateMcpServer(@PathVariable Long id, @RequestBody McpServer server) {
        return ApiResult.ok(mcpServerService.update(id, server));
    }

    @DeleteMapping("/mcp-servers/{id}")
    public ApiResult<Void> deleteMcpServer(@PathVariable Long id) {
        mcpServerService.delete(id);
        return ApiResult.ok();
    }

    // ---- 技能 ----

    @GetMapping("/skills")
    public ApiResult<List<Skill>> skills() {
        return ApiResult.ok(skillService.list());
    }

    @PostMapping("/skills")
    public ApiResult<Skill> createSkill(@RequestBody Skill skill) {
        return ApiResult.ok(skillService.create(skill));
    }

    @PatchMapping("/skills/{id}")
    public ApiResult<Skill> updateSkill(@PathVariable Long id, @RequestBody Skill skill) {
        return ApiResult.ok(skillService.update(id, skill));
    }

    @DeleteMapping("/skills/{id}")
    public ApiResult<Void> deleteSkill(@PathVariable Long id) {
        skillService.delete(id);
        return ApiResult.ok();
    }

    // ---- 对象存储 ----

    @GetMapping("/object-storage")
    public ApiResult<ObjectStorageVO> objectStorage() {
        return ApiResult.ok(objectStorageService.get());
    }

    @PutMapping("/object-storage")
    public ApiResult<ObjectStorageVO> saveObjectStorage(@RequestBody ObjectStorageSaveDTO dto) {
        return ApiResult.ok(objectStorageService.save(dto));
    }
}
