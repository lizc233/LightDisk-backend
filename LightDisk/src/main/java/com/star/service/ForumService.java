package com.star.service;

import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.star.model.dto.ForumCommentDTO;
import com.star.model.dto.ForumPostCreateDTO;
import com.star.model.dto.ForumQueryDTO;
import com.star.model.vo.ForumCommentVO;
import com.star.model.vo.ForumAttachmentDownloadVO;
import com.star.model.vo.ForumPostVO;

/**
 * 校园资料社区
 */
public interface ForumService {

    /** 发帖（含转发：quotePostId 非空即为转发） */
    Long createPost(ForumPostCreateDTO dto, Long userId);

    /** 删除帖子（作者或管理员） */
    void deletePost(Long postId, Long userId);

    /** 首页推荐流 */
    Page<ForumPostVO> feed(ForumQueryDTO dto, Long userId);

    /** 帖子详情（会累加浏览数） */
    ForumPostVO detail(Long postId, Long userId);

    /** 评论列表（时间序） */
    Page<ForumCommentVO> listComments(ForumQueryDTO dto, Long userId);

    /** 发表评论 / 回复 */
    ForumCommentVO addComment(ForumCommentDTO dto, Long userId);

    /** 点赞开关，返回操作后是否已点赞 */
    boolean toggleLike(Long postId, Long userId);

    /** 收藏开关：收藏时把资料保存到“社区收藏/帖子标题”，返回帖子标题目录 ID。 */
    Long toggleFavorite(Long postId, Long userId);

    /** 按发布快照解析附件下载，避免依赖作者可删除的逻辑 file 记录。 */
    ForumAttachmentDownloadVO resolveAttachmentDownload(Long attachmentId, Long userId);
}
