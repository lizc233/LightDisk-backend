package com.star.controller;

import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.star.common.Result;
import com.star.context.BaseContext;
import com.star.model.dto.ForumCommentDTO;
import com.star.model.dto.ForumPostCreateDTO;
import com.star.model.dto.ForumQueryDTO;
import com.star.model.vo.ForumCommentVO;
import com.star.model.vo.ForumPostVO;
import com.star.service.ForumService;
import io.swagger.annotations.Api;
import io.swagger.annotations.ApiOperation;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 校园资料社区接口
 */
@RestController
@RequestMapping("/api/forum")
@Slf4j
@Api(tags = "资料社区接口")
public class ForumController {

    @Autowired
    private ForumService forumService;

    @PostMapping("/create")
    @ApiOperation("发帖（含求助帖、转发）")
    public Result<Long> create(@RequestBody ForumPostCreateDTO dto) {
        return Result.success(forumService.createPost(dto, BaseContext.getCurrentId()));
    }

    @PostMapping("/delete")
    @ApiOperation("删除自己的帖子")
    public Result<Boolean> delete(@RequestBody ForumQueryDTO dto) {
        forumService.deletePost(dto == null ? null : dto.getPostId(), BaseContext.getCurrentId());
        return Result.success(true);
    }

    @PostMapping("/feed")
    @ApiOperation("首页推荐流")
    public Result<Page<ForumPostVO>> feed(@RequestBody(required = false) ForumQueryDTO dto) {
        return Result.success(forumService.feed(dto, BaseContext.getCurrentId()));
    }

    @PostMapping("/detail")
    @ApiOperation("帖子详情")
    public Result<ForumPostVO> detail(@RequestBody ForumQueryDTO dto) {
        return Result.success(forumService.detail(dto.getPostId(), BaseContext.getCurrentId()));
    }

    @PostMapping("/comment/list")
    @ApiOperation("评论列表（时间序）")
    public Result<Page<ForumCommentVO>> comments(@RequestBody ForumQueryDTO dto) {
        return Result.success(forumService.listComments(dto, BaseContext.getCurrentId()));
    }

    @PostMapping("/comment/add")
    @ApiOperation("发表评论 / 回复")
    public Result<ForumCommentVO> addComment(@RequestBody ForumCommentDTO dto) {
        return Result.success(forumService.addComment(dto, BaseContext.getCurrentId()));
    }

    @PostMapping("/like")
    @ApiOperation("点赞 / 取消点赞")
    public Result<Boolean> like(@RequestBody ForumQueryDTO dto) {
        return Result.success(forumService.toggleLike(dto.getPostId(), BaseContext.getCurrentId()));
    }

    @PostMapping("/favorite")
    @ApiOperation("收藏（附件自动转存到我的网盘）/ 取消收藏")
    public Result<Long> favorite(@RequestBody ForumQueryDTO dto) {
        return Result.success(forumService.toggleFavorite(dto.getPostId(), BaseContext.getCurrentId()));
    }
}
