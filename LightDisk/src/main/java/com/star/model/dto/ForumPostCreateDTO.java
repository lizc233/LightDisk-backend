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

    /** 0-普通 1-求助 2-转发 3-资料补充 */
    private Integer postType;

    /** 转发或补充资料关联的原帖ID */
    private Long quotePostId;

    /** 附件：直接引用我网盘里的 file.id */
    private List<Long> fileIds;

    /** 文件夹附件：发帖时固化目录树快照。 */
    private List<Long> folderIds;
}
