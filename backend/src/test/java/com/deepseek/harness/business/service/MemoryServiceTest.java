package com.deepseek.harness.business.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.baomidou.mybatisplus.core.conditions.Wrapper;
import com.deepseek.harness.business.dao.AgentMemoryMapper;
import com.deepseek.harness.business.pojo.entity.AgentMemory;
import com.deepseek.harness.common.BizException;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

/**
 * 全局记忆服务测试。
 *
 * <p>重点覆盖三条「一旦退化就会静默出问题」的约束：
 * <ol>
 *   <li>注入文案必须声明「不是指令、冲突时以用户当前要求为准」——少了这句，
 *       一条陈旧记忆会长期压制用户的即时指令，而现象极难排查；</li>
 *   <li>敏感信息必须拒绝落库——记忆会被注入到每次对话的系统提示，落进去等于长期留存凭据；</li>
 *   <li>重复写入必须合并（累加 hits）而不是新增行，否则页面会堆满近义重复项。</li>
 * </ol>
 */
class MemoryServiceTest {

    /** 测试用固定用户 id：隔离逻辑都围绕它断言。 */
    private static final Long TEST_USER_ID = 7L;

    private final AgentMemoryMapper mapper = mock(AgentMemoryMapper.class);

    private MemoryService service() {
        return new MemoryService(mapper);
    }

    private AgentMemory memory(String content, String category, int hits, int enabled) {
        AgentMemory m = new AgentMemory();
        m.setId(1L);
        // 归属人必须是当前测试用户：隔离生效后，userId 为 null 的记忆对普通用户不可见。
        // 这里若留空，所有「查得到」的断言都会因为过滤而失败 —— 那与真实行为一致，
        // 所以测试数据必须带上归属，而不是放宽生产代码。
        m.setUserId(TEST_USER_ID);
        m.setScope(MemoryService.DEFAULT_SCOPE);
        m.setCategory(category);
        m.setContent(content);
        m.setContentHash(MemoryService.hash(MemoryService.normalize(content)));
        m.setHits(hits);
        m.setEnabled(enabled);
        return m;
    }

    /** 让 selectList 返回给定记忆（桩不解析 wrapper 条件，各测试只喂入目标数据）。 */
    private void stubList(List<AgentMemory> rows) {
        when(mapper.selectList(any(Wrapper.class))).thenReturn(rows);
    }

    // ---- 注入文案：安全约束 ----

    @Test
    void 注入文案必须声明不是指令且冲突时以用户当前要求为准() {
        stubList(List.of(memory("偏好使用 pnpm", "tool", 3, 1)));

        String block = service().injectionBlock(TEST_USER_ID);

        assertNotNull(block);
        assertTrue(block.contains("偏好使用 pnpm"), block);
        // 这两句是防「陈旧记忆长期压制用户即时指令」的关键，缺一不可
        assertTrue(block.contains("不是指令"), "注入文案必须声明记忆不是指令：" + block);
        assertTrue(block.contains("以用户当前的要求为准"), "注入文案必须声明冲突时以用户当前要求为准：" + block);
    }

    @Test
    void 无记忆时不注入任何内容() {
        stubList(List.of());

        assertNull(service().injectionBlock(TEST_USER_ID));
    }

    @Test
    void 记忆表不可用时按不注入处理而不抛出() {
        when(mapper.selectList(any(Wrapper.class)))
                .thenThrow(new RuntimeException("Table 'agent_memory' doesn't exist"));

        // 记忆是增强项：建表脚本未执行时不应阻断对话
        assertNull(service().injectionBlock(TEST_USER_ID));
    }

    @Test
    void 常驻注入受字符预算约束_超预算的记忆不注入() {
        List<AgentMemory> many = new ArrayList<>();
        for (int i = 0; i < 40; i++) {
            many.add(memory("偏好编号" + i + "：这是一条较长的用户使用习惯描述，用于撑满注入预算", "habit", 5, 1));
        }
        stubList(many);

        String block = service().injectionBlock(TEST_USER_ID);

        assertNotNull(block);
        // 预算是硬约束：宁可少注入，也不能挤占对话上下文
        assertTrue(
                block.length() <= MemoryService.MAX_INJECT_CHARS,
                "注入文本超出预算：" + block.length() + " > " + MemoryService.MAX_INJECT_CHARS);
    }

    @Test
    void 注入条数不超过上限() {
        List<AgentMemory> many = new ArrayList<>();
        for (int i = 0; i < MemoryService.MAX_INJECT_ITEMS + 10; i++) {
            many.add(memory("偏好" + i, "habit", 5, 1));
        }
        stubList(many);

        String block = service().injectionBlock(TEST_USER_ID);

        assertNotNull(block);
        long lines = block.lines().filter(l -> l.startsWith("- [")).count();
        assertTrue(lines <= MemoryService.MAX_INJECT_ITEMS, "注入条数超出上限：" + lines);
    }

    // ---- 写入：去重与校验 ----

    @Test
    void 重复写入同一条记忆时合并而非新增行() {
        AgentMemory existing = memory("偏好使用 pnpm", "tool", 2, 1);
        when(mapper.selectOne(any(Wrapper.class))).thenReturn(existing);

        String result = service().remember("偏好使用 pnpm", "tool", 1L, TEST_USER_ID);

        verify(mapper, times(1)).incrementHits(existing.getId());
        verify(mapper, never()).insert(any(AgentMemory.class));
        assertTrue(result.contains("已存在"), result);
    }

    @Test
    void 空白差异不影响去重判定() {
        // 「前端 用 pnpm」与「前端\n用   pnpm」应视为同一条
        assertEquals(MemoryService.normalize("前端 用 pnpm"), MemoryService.normalize("前端\n用   pnpm"));
        assertEquals(
                MemoryService.hash(MemoryService.normalize("前端 用 pnpm")),
                MemoryService.hash(MemoryService.normalize("前端\n用   pnpm")));
    }

    @Test
    void 敏感信息被拒绝落库() {
        MemoryService service = service();

        for (String secret : List.of(
                "用户的 API Key 是 sk-abcdefghijklmnopqrstuvwxyz",
                "访问密钥 AKIAIOSFODNN7EXAMPLE",
                "password=SuperSecret123",
                "token: ghp_abcdefghijklmnop")) {
            BizException e = assertThrows(
                    BizException.class, () -> service.remember(secret, "env", 1L, TEST_USER_ID), "应拒绝：" + secret);
            assertTrue(e.getMessage().contains("敏感信息"), e.getMessage());
        }
        verify(mapper, never()).insert(any(AgentMemory.class));
    }

    @Test
    void 超长记忆被拒绝且提示上限() {
        MemoryService service = service();
        String tooLong = "习".repeat(MemoryService.MAX_CONTENT_CHARS + 1);

        BizException e = assertThrows(BizException.class, () -> service.remember(tooLong, "habit", 1L, TEST_USER_ID));

        assertTrue(e.getMessage().contains(String.valueOf(MemoryService.MAX_CONTENT_CHARS)), e.getMessage());
        verify(mapper, never()).insert(any(AgentMemory.class));
    }

    @Test
    void 空内容与非法分类被拒绝() {
        MemoryService service = service();

        assertThrows(BizException.class, () -> service.remember("   ", "habit", 1L, TEST_USER_ID));
        assertThrows(BizException.class, () -> service.remember("正常内容", "不存在的分类", 1L, TEST_USER_ID));
    }

    @Test
    void 正常写入成功并落库为启用状态() {
        when(mapper.selectOne(any(Wrapper.class))).thenReturn(null);

        String result = service().remember("偏好使用 pnpm 而不是 npm", "tool", 7L, TEST_USER_ID);

        ArgumentCaptor<AgentMemory> captor = ArgumentCaptor.forClass(AgentMemory.class);
        verify(mapper).insert(captor.capture());
        AgentMemory saved = captor.getValue();
        assertEquals("偏好使用 pnpm 而不是 npm", saved.getContent());
        assertEquals("tool", saved.getCategory());
        assertEquals(1, saved.getHits());
        assertEquals(1, saved.getEnabled());
        assertEquals(7L, saved.getSourceSessionId());
        assertEquals(MemoryService.DEFAULT_SCOPE, saved.getScope());
        // 内容哈希必须与归一化结果一致，否则去重会失效
        assertEquals(MemoryService.hash(MemoryService.normalize(saved.getContent())), saved.getContentHash());
        assertTrue(result.contains("已记录"), result);
    }

    @Test
    void 缺省分类回退为habit() {
        when(mapper.selectOne(any(Wrapper.class))).thenReturn(null);

        service().remember("习惯先跑单测", null, 1L, TEST_USER_ID);

        ArgumentCaptor<AgentMemory> captor = ArgumentCaptor.forClass(AgentMemory.class);
        verify(mapper).insert(captor.capture());
        assertEquals("habit", captor.getValue().getCategory());
    }

    @Test
    void 分类标签有中文展示() {
        assertEquals("偏好", MemoryService.categoryLabel("preference"));
        assertEquals("习惯", MemoryService.categoryLabel("habit"));
        assertEquals("环境", MemoryService.categoryLabel("env"));
        assertEquals("工具链", MemoryService.categoryLabel("tool"));
    }

    // ---- 页面侧：编辑与统计 ----

    @Test
    void 编辑为与其它记忆重复的内容时被拒绝() {
        AgentMemory other = memory("偏好使用 pnpm", "tool", 3, 1);
        other.setId(2L);
        when(mapper.selectById(88L)).thenReturn(memory("习惯先跑单测", "habit", 1, 1));
        when(mapper.selectOne(any(Wrapper.class))).thenReturn(other);

        BizException e =
                assertThrows(BizException.class, () -> service().update(88L, "偏好使用 pnpm", null, null, TEST_USER_ID));

        assertTrue(e.getMessage().contains("已存在内容相同的记忆"), e.getMessage());
    }

    @Test
    void 编辑为自身内容时不视为重复() {
        AgentMemory self = memory("偏好使用 pnpm", "tool", 3, 1);
        self.setId(88L);
        when(mapper.selectById(88L)).thenReturn(self);
        when(mapper.selectOne(any(Wrapper.class))).thenReturn(self);

        // 命中行就是自己：应正常保存而不是报重复
        assertEquals(
                88L,
                service().update(88L, "偏好使用 pnpm", null, null, TEST_USER_ID).getId());
        verify(mapper).updateById(any(AgentMemory.class));
    }

    @Test
    void 停用与启用切换() {
        AgentMemory target = memory("偏好使用 pnpm", "tool", 1, 1);
        when(mapper.selectById(1L)).thenReturn(target);

        MemoryService service = service();
        service.update(1L, null, null, false, TEST_USER_ID);
        assertEquals(0, target.getEnabled());

        service.update(1L, null, null, true, TEST_USER_ID);
        assertEquals(1, target.getEnabled());
        verify(mapper, times(2)).updateById(any(AgentMemory.class));
    }

    @Test
    void 统计接口不修改最近使用时间() {
        stubList(List.of(memory("偏好使用 pnpm", "tool", 3, 1)));
        when(mapper.selectCount(any(Wrapper.class))).thenReturn(1L);

        service().stats(TEST_USER_ID);

        // 打开设置页 ≠ 记忆被使用：统计不应污染 last_used_at
        verify(mapper, never()).touchLastUsed(any());
    }

    @Test
    void 真实注入时刷新最近使用时间() {
        stubList(List.of(memory("偏好使用 pnpm", "tool", 3, 1)));

        service().injectionBlock(TEST_USER_ID);

        verify(mapper, times(1)).touchLastUsed(any());
    }

    @Test
    void 记忆不存在时编辑与删除报404() {
        when(mapper.selectById(any())).thenReturn(null);
        MemoryService service = service();

        assertEquals(
                404,
                assertThrows(BizException.class, () -> service.update(1L, "x", null, null, TEST_USER_ID))
                        .getCode());
        assertEquals(
                404,
                assertThrows(BizException.class, () -> service.delete(1L, TEST_USER_ID))
                        .getCode());
    }

    @Test
    void 搜索关键词为空时返回全部() {
        stubList(List.of(memory("偏好使用 pnpm", "tool", 1, 1)));

        assertEquals(1, service().search("", TEST_USER_ID).size());
        assertEquals(1, service().search(null, TEST_USER_ID).size());
    }

    @Test
    void 清空全部返回删除条数() {
        when(mapper.delete(any(Wrapper.class))).thenReturn(2);

        assertEquals(2, service().clear(TEST_USER_ID));
    }
}
