package com.star.model.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/** 文件夹附件在发帖时固化的目录节点。 */
@Data
@TableName("forum_attachment_node")
public class ForumAttachmentNode {

    public static final int TYPE_FOLDER = 1;
    public static final int TYPE_FILE = 2;

    @TableId(type = IdType.AUTO)
    private Long id;
    private Long attachmentId;
    private Integer nodeType;
    private String relativePath;
    private String nodeName;
    private Long storageId;
    private Long fileSize;
    private Integer sortOrder;
    private LocalDateTime createdAt;
}
