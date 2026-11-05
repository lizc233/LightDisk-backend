package com.star.model.dto;

import lombok.Data;

/**
 * 评论 / 回复请求
 */
@Data
public class ForumCommentDTO {

    private Long postId;

    /** 回复目标评论ID；0 或不传表示一级评论 */
    private Long parentId;

    private String content;
}
