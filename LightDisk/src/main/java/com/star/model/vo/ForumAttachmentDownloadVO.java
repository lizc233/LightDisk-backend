package com.star.model.vo;

import lombok.Data;

import java.util.ArrayList;
import java.util.List;

/** 社区附件下载信息，仅在服务层与控制器之间传递。 */
@Data
public class ForumAttachmentDownloadVO {

    private String downloadName;
    private boolean archive;
    private String fileMd5;
    private List<BatchDownloadItemVO> items = new ArrayList<>();
}
