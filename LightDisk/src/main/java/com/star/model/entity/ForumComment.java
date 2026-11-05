package com.star.model.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * 帖子评论：只做两层（一级评论 + 回复），纯时间序
 */
@TableName("forum_comment")
@Data
public class ForumComment {

    @TableId(type = IdType.AUTO)
    private Long id;

    private Long postId;
    private Long userId;
    /** 0-一级评论；否则为被回复的评论ID */
    private Long parentId;
    private String content;
    /** 1-正常 0-已删除 */
    private Integer status;
    private LocalDateTime createdAt;
}
