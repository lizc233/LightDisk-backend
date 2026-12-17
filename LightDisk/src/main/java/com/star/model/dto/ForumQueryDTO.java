package com.star.model.dto;

import lombok.Data;

/**
 * 社区列表 / 检索请求
 */
@Data
public class ForumQueryDTO {

    private Integer pageNum = 1;

    private Integer pageSize = 20;

    /** 分类筛选，空表示全部 */
    private String category;

    /** 0-普通 1-求助 2-转发 3-资料补充；null 表示不限 */
    private Integer postType;

    /** 标题/正文关键词，走 SQL LIKE */
    private String keyword;

    /** 只看我发的（我的帖子） */
    private Boolean onlyMine;

    /** 帖子ID（详情、评论列表、点赞、收藏等单帖操作复用） */
    private Long postId;

    private Long supplementToPostId;
}
