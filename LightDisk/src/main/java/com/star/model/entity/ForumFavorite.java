package com.star.model.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * 帖子收藏记录。新版附件统一保存到“社区收藏/帖子标题”，
 * savedFolderId 指向该资料包；取消收藏不会删除已经保存的网盘资产。
 */
@TableName("forum_favorite")
@Data
public class ForumFavorite {

    @TableId(type = IdType.AUTO)
    private Long id;

    private Long postId;
    private Long userId;
    /** 兼容旧收藏数据：转存生成的 file.id，逗号分隔。 */
    private String fileIds;
    /** 新版统一保存到“社区收藏/帖子标题”，记录帖子标题目录。 */
    private Long savedFolderId;
    private LocalDateTime createdAt;
}
