package com.star.model.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * 帖子附件：只保存对 file 表的引用，不持有物理文件，
 * 因此同一份资料被多个帖子引用时磁盘上仍只有一份（复用 MD5 内容寻址）
 */
@TableName("forum_attachment")
@Data
public class ForumAttachment {

    @TableId(type = IdType.AUTO)
    private Long id;

    private Long postId;
    /** 指向 file.id（用户网盘文件记录） */
    private Long fileId;
    /** 冗余，避免列表联表 */
    private String fileName;
    private Long fileSize;
    private String fileType;
    private Integer sortOrder;
    private LocalDateTime createdAt;
}
