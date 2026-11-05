package com.star.model.vo;

import lombok.Data;

import java.time.LocalDateTime;

/**
 * 评论视图对象
 */
@Data
public class ForumCommentVO {

    private Long id;
    private Long postId;
    private Long userId;
    private String authorName;

    /** 0-一级评论 */
    private Long parentId;
    /** 回复目标作者名，便于前端展示「回复 @xxx」 */
    private String replyToName;

    private String content;
    private Boolean mine;
    private LocalDateTime createdAt;
}
