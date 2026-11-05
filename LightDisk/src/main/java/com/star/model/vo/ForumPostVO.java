package com.star.model.vo;

import lombok.Data;

import java.time.LocalDateTime;
import java.util.List;

/**
 * 帖子视图对象
 */
@Data
public class ForumPostVO {

    private Long id;
    private Long userId;
    private String authorName;

    private String title;
    /** 详情页返回完整正文 */
    private String content;
    /** 列表页返回摘要，避免正文过大 */
    private String summary;

    private String category;
    private String courseCode;
    private Integer postType;

    private Long quotePostId;
    private String quoteTitle;

    private Long likeCount;
    private Long commentCount;
    private Long favoriteCount;
    private Long viewCount;

    /** 当前用户是否已点赞 / 已收藏 */
    private Boolean liked;
    private Boolean favorited;
    /** 是否本人发布 */
    private Boolean mine;

    /** 附件数量（列表页展示角标） */
    private Integer attachmentCount;
    /** 附件明细（详情页返回） */
    private List<ForumAttachmentVO> attachments;

    private LocalDateTime createdAt;
}
