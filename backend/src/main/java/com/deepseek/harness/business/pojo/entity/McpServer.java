package com.deepseek.harness.business.pojo.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

/** MCP Server 配置实体（设置-MCP）。 */
@Data
@TableName("mcp_server")
public class McpServer {

    @TableId(type = IdType.AUTO)
    private Long id;

    /**
     * 归属用户 id（sys_user.id）。
     *
     * <p><b>null 的语义</b>：历史数据（本分支之前写入的行）没有归属人。
     * 查询时统一用两种语义区分（见 docs/design/user-isolation/ 第二节）：
     *
     * <ul>
     *   <li>「我的」（写操作前校验归属）：{@code user_id = ?}，匹配不到 null；</li>
     *   <li>「我能用的」（运行期兜底）：{@code user_id = ? OR user_id IS NULL}。</li>
     * </ul>
     */
    private Long userId;

    /** 显示名称。 */
    private String name;

    /** 传输方式：stdio / http。 */
    private String transport;

    /** stdio 启动命令（如 npx）。 */
    private String command;

    /** stdio 参数，JSON 数组字符串。 */
    private String args;

    /** 附加环境变量，JSON 对象字符串。 */
    private String env;

    /** http 端点地址（Streamable HTTP）。 */
    private String url;

    /** http 请求头，JSON 对象字符串。 */
    private String headers;

    /** 是否启用：1 是 / 0 否。 */
    private Integer enabled;
}
