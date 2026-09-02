package com.deepseek.harness.business.pojo.vo;

import java.time.LocalDateTime;
import lombok.AllArgsConstructor;
import lombok.Data;

/** 会话视图对象：time 为相对时间的展示文本（如「10 分钟前」）。 */
@Data
@AllArgsConstructor
public class SessionVO {

    private Long id;

    private String uuid;

    private String title;

    private Boolean active;

    private String time;

    private LocalDateTime updatedAt;
}
