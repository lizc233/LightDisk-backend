package com.star.model.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * 社区帖子
 * 计数字段冗余在此表，写热点由 Redis 承接后异步回写（绝对量覆盖，幂等）
 */
@TableName("forum_post")
@Data
public class ForumPost {

    @TableId(type = IdType.AUTO)
    private Long id;

    private Long userId;
    private String title;
    private String content;
    /** 分类：课程资料 / 考研 / 竞赛 / 求助 / 其他 */
    private String category;
    /** 课程码，如 CS101，用于画像与检索 */
    private String courseCode;
    /** 0-普通 1-求助 2-转发 */
    private Integer postType;
    /** 转发引用的原帖ID */
    private Long quotePostId;
    /** 1-正常 0-已删除 */
    private Integer status;

    private Integer likeCount;
    private Integer commentCount;
    private Integer favoriteCount;
    private Integer viewCount;

    private LocalDateTime createdAt;
    private LocalDateTime updatedAt;
}
