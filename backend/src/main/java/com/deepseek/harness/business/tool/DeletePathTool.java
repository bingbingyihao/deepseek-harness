package com.deepseek.harness.business.tool;

import com.fasterxml.jackson.databind.JsonNode;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import org.springframework.stereotype.Component;

/**
 * 写操作工具：删除工作区内的文件或目录。
 *
 * <p>安全约束：
 * <ul>
 *   <li>文件可直接删除；
 *   <li>目录默认只允许删除<b>空目录</b>；删除非空目录必须显式传 {@code recursive=true}，
 *       避免模型「以为删个空目录」却清掉整棵子树；
 *   <li>工作区根目录本身不允许删除（含 {@code path=""} / {@code "."} 的写法）。
 * </ul>
 */
@Component
public class DeletePathTool implements Tool {

    /** 递归删除时最多处理的条目数（防御性上限，避免极端目录树拖垮线程）。 */
    private static final int MAX_ENTRIES = 20_000;

    @Override
    public String name() {
        return "delete_path";
    }

    @Override
    public String description() {
        return "删除工作区内的文件或目录（相对工作区根目录）。文件直接删除；目录默认只允许删除空目录，" + "删除非空目录必须显式设置 recursive=true。工作区根目录不可删除。删除不可恢复，请谨慎使用。";
    }

    @Override
    public String capability() {
        return ToolRegistry.CAP_WRITE;
    }

    @Override
    public Map<String, Object> parameters() {
        return Map.of(
                "type",
                "object",
                "properties",
                Map.of(
                        "path", Map.of("type", "string", "description", "要删除的文件或目录（相对工作区根目录）"),
                        "recursive", Map.of("type", "boolean", "description", "删除非空目录时必须显式设为 true，默认 false")),
                "required",
                List.of("path"),
                "additionalProperties",
                false);
    }

    @Override
    public ToolResult execute(ToolContext ctx, JsonNode args) {
        String rel = requireText(args, "path");
        boolean recursive = args != null
                && args.get("recursive") != null
                && args.get("recursive").asBoolean(false);
        try {
            Path target = ctx.resolve(rel);
            Path root = ctx.root().toAbsolutePath().normalize();
            if (target.equals(root)) {
                return ToolResult.error("不允许删除工作区根目录");
            }
            if (!Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
                return ToolResult.error("路径不存在: " + rel);
            }
            // NOFOLLOW：若 target 本身是指向目录的符号链接，只删链接本身，绝不进入其目标目录
            if (Files.isDirectory(target, LinkOption.NOFOLLOW_LINKS) && !Files.isSymbolicLink(target)) {
                List<Path> children = listChildren(target);
                if (!children.isEmpty() && !recursive) {
                    return ToolResult.error("目录非空（" + children.size() + " 个直接子项），如确认删除请设置 recursive=true: " + rel);
                }
                if (children.isEmpty()) {
                    Files.delete(target);
                    return ToolResult.ok("已删除空目录：" + rel);
                }
                int[] count = {0};
                boolean ok = deleteRecursively(target, count);
                if (!ok) {
                    return ToolResult.error("删除目录未完全成功（可能被占用），已删除 " + count[0] + " 个条目的部分内容: " + rel);
                }
                return ToolResult.ok("已递归删除目录：" + rel + "（共 " + count[0] + " 个条目）");
            }
            if (Files.isSymbolicLink(target)) {
                // 符号链接只删链接本体，目标（可能在工作区之外）不受影响
                Files.delete(target);
                return ToolResult.ok("已删除符号链接：" + rel + "（链接指向的目标未受影响）");
            }
            Files.delete(target);
            return ToolResult.ok("已删除文件：" + rel);
        } catch (IllegalStateException | IOException | IllegalArgumentException e) {
            return ToolResult.error(e.getMessage());
        }
    }

    @Override
    public String preview(ToolContext ctx, JsonNode args) {
        try {
            String rel = requireText(args, "path");
            boolean recursive = args != null
                    && args.get("recursive") != null
                    && args.get("recursive").asBoolean(false);
            Path target = ctx.resolve(rel);
            if (!Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
                return "删除：" + rel + "（路径不存在，执行会被拒绝）";
            }
            if (Files.isSymbolicLink(target)) {
                return "删除符号链接：" + rel + "（只删链接本体，链接指向的目标不受影响）";
            }
            if (Files.isDirectory(target, LinkOption.NOFOLLOW_LINKS)) {
                int children = listChildren(target).size();
                return "删除目录：" + rel + "（直接子项 " + children + " 个"
                        + (children > 0 && !recursive ? "，未设置 recursive 会被拒绝" : "，将连同子项一并删除") + "）";
            }
            return "删除文件：" + rel + "（" + Files.size(target) + " 字节）";
        } catch (Exception e) {
            return null;
        }
    }

    /** 目录的直接子项（读取失败时返回空列表，交由后续步骤兜底）。 */
    private static List<Path> listChildren(Path dir) {
        List<Path> children = new ArrayList<>();
        try (Stream<Path> stream = Files.list(dir)) {
            stream.forEach(children::add);
        } catch (IOException ignored) {
            // 不可读目录按「无子项」处理；真正的删除失败会在 delete 时抛出
        }
        return children;
    }

    /**
     * 自底向上递归删除（先删子项再删目录），返回是否全部成功。
     *
     * <p>不用 {@code Files.walk} 的流式删除，是为了在部分失败时停下并如实汇报已删除数量。
     *
     * <p><b>符号链接必须按 NOFOLLOW 判定</b>：{@code Files.isDirectory(child)} 默认跟随链接，
     * 于是「工作区/dir/link → 工作区外目录」会让递归进入链接目标，把工作区之外的**真实文件**删掉
     * （{@link ToolContext#resolve} 的逃逸防护只校验传入路径本身，覆盖不到目录内部嵌套的链接）。
     * 用 NOFOLLOW 后，符号链接被当作普通条目删除——删的是链接本身，链接目标毫发无损。
     */
    private static boolean deleteRecursively(Path dir, int[] count) throws IOException {
        if (count[0] >= MAX_ENTRIES) {
            return false;
        }
        List<Path> children = listChildren(dir);
        // 先深后浅：文件优先，目录最后（同一层内按路径长度/名称排序保证确定性）
        children.sort(Comparator.comparing(Path::toString));
        for (Path child : children) {
            if (count[0] >= MAX_ENTRIES) {
                return false;
            }
            // NOFOLLOW_LINKS：符号链接一律不进递归，只删链接本身
            if (Files.isDirectory(child, LinkOption.NOFOLLOW_LINKS) && !Files.isSymbolicLink(child)) {
                if (!deleteRecursively(child, count)) {
                    return false;
                }
            } else {
                Files.delete(child);
                count[0]++;
            }
        }
        Files.delete(dir);
        count[0]++;
        return true;
    }
}
