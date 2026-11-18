package com.deepseek.harness.business.pojo.vo;

import java.util.List;
import lombok.AllArgsConstructor;
import lombok.Data;

/**
 * 一页数据 + 是否还有更早的。
 *
 * <p>为什么不用「总数 + 页码」：消息量会随对话持续增长，每次分页都 count(*) 是白花的开销；
 * 而且消息在生成过程中会不断追加，页码会漂移。游标（{@code nextBefore}）+ 布尔 hasMore
 * 既便宜又稳定。
 *
 * @param <T> 条目类型
 */
@Data
@AllArgsConstructor
public class PageVO<T> {

    private List<T> items;

    /** 是否还有更早的数据（前端据此决定要不要显示「加载更早」）。 */
    private boolean hasMore;

    /**
     * 下一页的游标（取更早一页时把它作为 before 参数）；没有更多时为 null。
     *
     * <p>语义由各接口自己定义（消息用 id，提交用 hash 等），前端只负责原样回传。
     */
    private Long nextBefore;
}
