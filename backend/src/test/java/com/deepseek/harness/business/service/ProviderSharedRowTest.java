package com.deepseek.harness.business.service;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 钉住「可见范围」与「归属」两个查询必须分开。
 *
 * <p>要防的 bug 很具体：{@code selectOwned(userId)} 的条件是
 * {@code user_id = ? OR user_id IS NULL}——它把「默认提供给所有用户」的共享行
 * （user_id IS NULL）也带进来了。若拿它当「这个用户自己有没有配置」，
 * 那么只要库里存在一条共享行，新用户就永远不会被播种，所有人共用同一条。
 *
 * <p>这就是「admin 的 3 个提供商里那个"没绑定"的，也被其他用户查出来」的成因。
 *
 * <p>为什么用源码断言而非运行时断言：MyBatis-Plus 的 Lambda 条件需要容器初始化
 * 才能解析实体元数据，脱离 Spring 构造 wrapper 会抛
 * "can not find lambda cache"。而这里要表达的是「两个查询的 WHERE 条件必须不同」
 * 这件事本身，读源码足够精确，也不依赖运行环境。
 */
class ProviderSharedRowTest {

    private static final Path SRC = Path.of("src/main/java/com/deepseek/harness/business/service/ProviderService.java");

    private String source() throws Exception {
        return Files.readString(SRC);
    }

    /** 取某个方法的方法体（从签名到下一个同级方法结束，粗略但够用）。 */
    private String bodyOf(String src, String signature) {
        int start = src.indexOf(signature);
        assertTrue(start >= 0, "没找到方法: " + signature);
        // 从签名往后找第一个 "}\n\n"，作为方法体结束
        int end = src.indexOf("\n    }", start);
        assertTrue(end > start, "方法体解析失败: " + signature);
        return src.substring(start, end);
    }

    @Test
    @DisplayName("selectMine 只按 user_id 精确匹配，绝不能含 IS NULL")
    void selectMineIsOwnershipOnly() throws Exception {
        String body = bodyOf(source(), "private List<ModelProvider> selectMine(");
        assertTrue(body.contains("ModelProvider::getUserId"), "应按 user_id 过滤: " + body);
        assertFalse(body.toUpperCase().contains("IS NULL"), "归属查询不能包含 IS NULL，否则共享行会被当成该用户自己的: " + body);
    }

    @Test
    @DisplayName("可见范围查询（selectOwned）刻意包含 IS NULL，让共享行对所有用户可见")
    void visibleScopeIncludesShared() throws Exception {
        String body = bodyOf(source(), "private List<ModelProvider> selectOwned(");
        assertTrue(body.toUpperCase().contains("ISNULL"), "可见范围应包含共享行（这是「默认提供给所有用户」的实现方式）: " + body);
    }

    @Test
    @DisplayName("播种判据用 selectMine，不是 selectOwned")
    void seedingUsesOwnershipQuery() throws Exception {
        String body = bodyOf(source(), "private void ensureSeeded(Long userId)");
        assertTrue(body.contains("selectMine"), "播种判据必须是「他自己有没有」，用 selectOwned 会导致存在共享行时永不播种: " + body);
        assertFalse(body.contains("selectOwned"), "播种判据不能使用可见范围查询: " + body);
    }

    @Test
    @DisplayName("active 查找：先找自己的，再回落到共享行")
    void activePrefersOwn() throws Exception {
        String body = bodyOf(source(), "public ModelProvider active(Long userId)");
        int mine = body.indexOf("selectMine");
        int owned = body.indexOf("selectOwned");
        assertTrue(mine >= 0, "应先查自己的: " + body);
        assertTrue(owned > mine, "共享行只能作为兜底（在自己的之后）: " + body);
    }

    @Test
    @DisplayName("两个查询方法都存在且为 private")
    void bothQueryMethodsExist() throws Exception {
        for (String name : new String[] {"selectOwned", "selectMine"}) {
            Method m = ProviderService.class.getDeclaredMethod(name, Long.class);
            assertTrue(Modifier.isPrivate(m.getModifiers()), name + " 应为 private");
        }
    }
}
