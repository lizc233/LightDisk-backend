package com.star.model.dto;

import lombok.Data;

import java.util.List;

/**
 * 发帖 / 转发请求
 */
@Data
public class ForumPostCreateDTO {

    private String title;

    private String content;

    /** 分类：课程资料 / 考研 / 竞赛 / 求助 / 其他 */
    private String category;

    /** 课程码，如 CS101，可为空 */
    private String courseCode;

    /** 0-普通 1-求助（由前端「求助」区发帖时传 1） */
    private Integer postType;

    /** 转发时引用原帖ID */
    private Long quotePostId;

    /** 附件：直接引用我网盘里的 file.id */
    private List<Long> fileIds;
}
