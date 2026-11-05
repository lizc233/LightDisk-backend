package com.star.model.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * 帖子收藏记录。收藏带附件时会同时把附件转存到我的网盘，
 * fileIds 保存转存产生的 file.id，便于取消收藏时释放引用。
 */
@TableName("forum_favorite")
@Data
public class ForumFavorite {

    @TableId(type = IdType.AUTO)
    private Long id;

    private Long postId;
    private Long userId;
    /** 转存生成的 file.id，逗号分隔；无附件为空 */
    private String fileIds;
    private LocalDateTime createdAt;
}
