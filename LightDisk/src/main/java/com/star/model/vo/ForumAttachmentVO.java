package com.star.model.vo;

import lombok.Data;

/**
 * 帖子附件视图对象（只暴露展示所需字段，不暴露物理路径）
 */
@Data
public class ForumAttachmentVO {

    private Long fileId;
    private String fileName;
    private Long fileSize;
    private String fileType;
}
