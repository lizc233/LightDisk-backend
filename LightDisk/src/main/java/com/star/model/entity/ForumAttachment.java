package com.star.model.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * 帖子顶层附件。单文件直接保存 storage_file 快照引用，文件夹的内部节点
 * 保存在 forum_attachment_node；二者都只增加引用计数，不复制物理文件。
 */
@TableName("forum_attachment")
@Data
public class ForumAttachment {

    public static final int TYPE_FILE = 1;
    public static final int TYPE_FOLDER = 2;

    @TableId(type = IdType.AUTO)
    private Long id;

    private Long postId;
    private Integer itemType;
    /** 指向 file.id（用户网盘文件记录） */
    private Long fileId;
    /** 文件附件发布时固定的物理存储引用 */
    private Long storageId;
    /** 文件夹附件的源目录，仅用于校验和审计 */
    private Long sourceFolderId;
    /** 冗余，避免列表联表 */
    private String fileName;
    private Long fileSize;
    private String fileType;
    private Integer childFileCount;
    private Integer childFolderCount;
    private Integer sortOrder;
    private LocalDateTime createdAt;
}
