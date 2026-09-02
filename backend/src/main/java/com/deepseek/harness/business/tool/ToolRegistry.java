package com.deepseek.harness.business.tool;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.springframework.stereotype.Component;

/**
 * 内置工具注册表：收集所有 {@link Tool} Bean，并按权限类别产出 OpenAI tools 定义。
 */
@Component
public class ToolRegistry {

    public static final String CAP_INFO = "info";
    public static final String CAP_READ = "read";
    public static final String CAP_WRITE = "write";

    private final Map<String, Tool> byName;

    public ToolRegistry(List<Tool> tools) {
        this.byName = tools.stream().collect(Collectors.toUnmodifiableMap(Tool::name, Function.identity()));
    }

    public Tool get(String name) {
        return byName.get(name);
    }

    public List<String> names() {
        return byName.values().stream().map(Tool::name).toList();
    }

    /**
     * 按权限类别过滤并输出 OpenAI {@code tools} 定义。
     *
     * @param capabilities 允许的类别（info/read/write）
     */
    public List<Map<String, Object>> definitions(Set<String> capabilities) {
        return byName.values().stream()
                .filter(t -> capabilities == null || capabilities.contains(t.capability()))
                .map(t -> {
                    Map<String, Object> fn = new LinkedHashMap<>();
                    fn.put("name", t.name());
                    fn.put("description", t.description());
                    fn.put("parameters", t.parameters());
                    Map<String, Object> def = new LinkedHashMap<>();
                    def.put("type", "function");
                    def.put("function", fn);
                    return def;
                })
                .toList();
    }
}
