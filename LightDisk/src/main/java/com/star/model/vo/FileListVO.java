package com.star.model.vo;

import lombok.Data;

import java.time.LocalDateTime;
import java.util.Date;
import java.util.List;
import java.util.Map;

@Data
public class FileListVO {
    private Long id;
    private String name;
    private String type;
    private Long size;
    private String ext;
    private LocalDateTime updateTime;
    private Integer isFavorite;
    /** 文件身上的标签：[{id,name,color}] */
    private List<Map<String, Object>> tags;
    /** 搜索命中位置：name / content / both */
    private String matchType;
    /** 正文命中附近的纯文本摘要 */
    private String contentSnippet;
    /** 正文索引状态，当前搜索结果通常为 SUCCESS */
    private String indexStatus;
}
