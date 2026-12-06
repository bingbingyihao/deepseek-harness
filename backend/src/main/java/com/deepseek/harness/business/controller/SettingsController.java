package com.deepseek.harness.business.controller;

import com.deepseek.harness.business.pojo.dto.MemorySaveDTO;
import com.deepseek.harness.business.pojo.dto.ObjectStorageSaveDTO;
import com.deepseek.harness.business.pojo.dto.ProviderSaveDTO;
import com.deepseek.harness.business.pojo.dto.VisionSaveDTO;
import com.deepseek.harness.business.pojo.dto.VisionTestDTO;
import com.deepseek.harness.business.pojo.entity.McpServer;
import com.deepseek.harness.business.pojo.entity.Skill;
import com.deepseek.harness.business.pojo.vo.McpServerVO;
import com.deepseek.harness.business.pojo.vo.MemoryVO;
import com.deepseek.harness.business.pojo.vo.ObjectStorageVO;
import com.deepseek.harness.business.pojo.vo.ProviderVO;
import com.deepseek.harness.business.pojo.vo.VisionConfigVO;
import com.deepseek.harness.business.service.ImageRecognitionService;
import com.deepseek.harness.business.service.McpServerService;
import com.deepseek.harness.business.service.MemoryService;
import com.deepseek.harness.business.service.ObjectStorageService;
import com.deepseek.harness.business.service.ProviderService;
import com.deepseek.harness.business.service.SkillService;
import com.deepseek.harness.business.service.VisionConfigService;
import com.deepseek.harness.common.ApiResult;
import com.deepseek.harness.config.AuthFilter;
import jakarta.validation.Valid;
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
import org.springframework.web.bind.annotation.RequestAttribute;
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
    private final VisionConfigService visionConfigService;
    private final ImageRecognitionService imageRecognitionService;
    private final MemoryService memoryService;

    // ---- 模型提供商（按登录用户隔离：userId 一律取自登录态，不接受前端传参） ----

    /** 内置模型提供商预设列表。 */
    @GetMapping("/providers/presets")
    public ApiResult<List<Map<String, Object>>> presets() {
        return ApiResult.ok(providerService.presets());
    }

    @GetMapping("/providers")
    public ApiResult<List<ProviderVO>> providers(
            @RequestAttribute(name = AuthFilter.ATTR_USER_ID, required = false) Long userId) {
        return ApiResult.ok(providerService.list(userId));
    }

    @PostMapping("/providers")
    public ApiResult<ProviderVO> createProvider(
            @RequestBody ProviderSaveDTO dto,
            @RequestAttribute(name = AuthFilter.ATTR_USER_ID, required = false) Long userId) {
        return ApiResult.ok(providerService.create(dto, userId));
    }

    @PatchMapping("/providers/{id}")
    public ApiResult<ProviderVO> updateProvider(
            @PathVariable Long id,
            @RequestBody ProviderSaveDTO dto,
            @RequestAttribute(name = AuthFilter.ATTR_USER_ID, required = false) Long userId) {
        return ApiResult.ok(providerService.update(id, dto, userId));
    }

    @DeleteMapping("/providers/{id}")
    public ApiResult<Void> deleteProvider(
            @PathVariable Long id, @RequestAttribute(name = AuthFilter.ATTR_USER_ID, required = false) Long userId) {
        providerService.delete(id, userId);
        return ApiResult.ok();
    }

    /** 设为当前对话生效提供商（只在该用户范围内切换）。 */
    @PostMapping("/providers/{id}/activate")
    public ApiResult<ProviderVO> activateProvider(
            @PathVariable Long id, @RequestAttribute(name = AuthFilter.ATTR_USER_ID, required = false) Long userId) {
        return ApiResult.ok(providerService.activate(id, userId));
    }

    // ---- MCP Server ----

    @GetMapping("/mcp-servers")
    public ApiResult<List<McpServerVO>> mcpServers(
            @RequestAttribute(name = AuthFilter.ATTR_USER_ID, required = false) Long userId) {
        return ApiResult.ok(mcpServerService.list(userId));
    }

    @PostMapping("/mcp-servers")
    public ApiResult<McpServerVO> createMcpServer(
            @RequestBody McpServer server,
            @RequestAttribute(name = AuthFilter.ATTR_USER_ID, required = false) Long userId) {
        return ApiResult.ok(mcpServerService.create(server, userId));
    }

    @PatchMapping("/mcp-servers/{id}")
    public ApiResult<McpServerVO> updateMcpServer(
            @PathVariable Long id,
            @RequestBody McpServer server,
            @RequestAttribute(name = AuthFilter.ATTR_USER_ID, required = false) Long userId) {
        return ApiResult.ok(mcpServerService.update(id, server, userId));
    }

    @DeleteMapping("/mcp-servers/{id}")
    public ApiResult<Void> deleteMcpServer(
            @PathVariable Long id, @RequestAttribute(name = AuthFilter.ATTR_USER_ID, required = false) Long userId) {
        mcpServerService.delete(id, userId);
        return ApiResult.ok();
    }

    // ---- 技能 ----

    @GetMapping("/skills")
    public ApiResult<List<Skill>> skills(
            @RequestAttribute(name = AuthFilter.ATTR_USER_ID, required = false) Long userId) {
        return ApiResult.ok(skillService.list(userId));
    }

    @PostMapping("/skills")
    public ApiResult<Skill> createSkill(
            @RequestBody Skill skill, @RequestAttribute(name = AuthFilter.ATTR_USER_ID, required = false) Long userId) {
        return ApiResult.ok(skillService.create(skill, userId));
    }

    @PatchMapping("/skills/{id}")
    public ApiResult<Skill> updateSkill(
            @PathVariable Long id,
            @RequestBody Skill skill,
            @RequestAttribute(name = AuthFilter.ATTR_USER_ID, required = false) Long userId) {
        return ApiResult.ok(skillService.update(id, skill, userId));
    }

    @DeleteMapping("/skills/{id}")
    public ApiResult<Void> deleteSkill(
            @PathVariable Long id, @RequestAttribute(name = AuthFilter.ATTR_USER_ID, required = false) Long userId) {
        skillService.delete(id, userId);
        return ApiResult.ok();
    }
    // ---- 全局记忆 ----

    /** 记忆列表（含停用项；按确认次数与更新时间倒序）。 */
    @GetMapping("/memories")
    public ApiResult<List<MemoryVO>> memories(
            @RequestAttribute(name = AuthFilter.ATTR_USER_ID, required = false) Long userId) {
        return ApiResult.ok(
                memoryService.list(userId).stream().map(MemoryVO::of).toList());
    }

    /** 记忆统计：条数与常驻注入占用（页面头部展示）。 */
    @GetMapping("/memories/stats")
    public ApiResult<Map<String, Object>> memoryStats(
            @RequestAttribute(name = AuthFilter.ATTR_USER_ID, required = false) Long userId) {
        return ApiResult.ok(memoryService.stats(userId));
    }

    /** 手动新增记忆（与模型写入共用同一套去重与敏感信息校验）。 */
    @PostMapping("/memories")
    public ApiResult<MemoryVO> createMemory(
            @RequestBody MemorySaveDTO dto,
            @RequestAttribute(name = AuthFilter.ATTR_USER_ID, required = false) Long userId) {
        return ApiResult.ok(MemoryVO.of(memoryService.create(dto.getContent(), dto.getCategory(), userId)));
    }

    /** 编辑记忆（内容/分类/启用状态可单独更新）。 */
    @PatchMapping("/memories/{id}")
    public ApiResult<MemoryVO> updateMemory(
            @PathVariable Long id,
            @RequestBody MemorySaveDTO dto,
            @RequestAttribute(name = AuthFilter.ATTR_USER_ID, required = false) Long userId) {
        return ApiResult.ok(
                MemoryVO.of(memoryService.update(id, dto.getContent(), dto.getCategory(), dto.getEnabled(), userId)));
    }

    @DeleteMapping("/memories/{id}")
    public ApiResult<Void> deleteMemory(
            @PathVariable Long id, @RequestAttribute(name = AuthFilter.ATTR_USER_ID, required = false) Long userId) {
        memoryService.delete(id, userId);
        return ApiResult.ok();
    }

    /** 清空全部记忆（返回删除条数）。 */
    @DeleteMapping("/memories")
    public ApiResult<Map<String, Object>> clearMemories(
            @RequestAttribute(name = AuthFilter.ATTR_USER_ID, required = false) Long userId) {
        return ApiResult.ok(Map.of("deleted", memoryService.clear(userId)));
    }

    // ---- 对象存储 ----

    @GetMapping("/object-storage")
    public ApiResult<ObjectStorageVO> objectStorage(
            @RequestAttribute(name = AuthFilter.ATTR_USER_ID, required = false) Long userId) {
        return ApiResult.ok(objectStorageService.get(userId));
    }

    @PutMapping("/object-storage")
    public ApiResult<ObjectStorageVO> saveObjectStorage(
            @RequestBody ObjectStorageSaveDTO dto,
            @RequestAttribute(name = AuthFilter.ATTR_USER_ID, required = false) Long userId) {
        return ApiResult.ok(objectStorageService.save(dto, userId));
    }

    // ---- 图片识别（多模态：默认通义千问 VL） ----

    /** 内置图片识别预设列表。 */
    @GetMapping("/vision/presets")
    public ApiResult<List<Map<String, Object>>> visionPresets() {
        return ApiResult.ok(visionConfigService.presets());
    }

    @GetMapping("/vision")
    public ApiResult<VisionConfigVO> vision(
            @RequestAttribute(name = AuthFilter.ATTR_USER_ID, required = false) Long userId) {
        return ApiResult.ok(visionConfigService.get(userId));
    }

    @PutMapping("/vision")
    public ApiResult<VisionConfigVO> saveVision(
            @RequestBody VisionSaveDTO dto,
            @RequestAttribute(name = AuthFilter.ATTR_USER_ID, required = false) Long userId) {
        return ApiResult.ok(visionConfigService.save(dto, userId));
    }

    /**
     * 测试识别：用当前保存的图片识别配置对「已上传附件」做一次真实调用。
     *
     * <p>图片限定为对象存储附件 key，避免把本机任意文件路径暴露给该接口；
     * 失败时沿用业务异常返回可读原因（如 Key 未配置、模型名错误、图片过大）。
     */
    @PostMapping("/vision/test")
    public ApiResult<Map<String, Object>> testVision(@Valid @RequestBody VisionTestDTO dto) {
        ImageRecognitionService.Recognition result =
                imageRecognitionService.recognize(List.of(dto.getKey()), dto.getPrompt(), "attachment", null);
        return ApiResult.ok(Map.of(
                "text", result.text(),
                "model", result.model(),
                "imageCount", result.imageCount(),
                "elapsedMs", result.elapsedMs(),
                "usage", result.usage()));
    }
}
