package com.star.controller;

import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.star.common.Result;
import com.star.context.BaseContext;
import com.star.model.dto.ForumCommentDTO;
import com.star.model.dto.ForumPostCreateDTO;
import com.star.model.dto.ForumQueryDTO;
import com.star.model.vo.ForumCommentVO;
import com.star.model.vo.ForumAttachmentDownloadVO;
import com.star.model.vo.BatchDownloadItemVO;
import com.star.model.vo.ForumPostVO;
import com.star.service.ForumService;
import com.star.utils.RangeFileWriter;
import io.swagger.annotations.Api;
import io.swagger.annotations.ApiOperation;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;
import java.io.BufferedOutputStream;
import java.io.FileInputStream;
import java.io.InputStream;
import java.util.HashSet;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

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

    @GetMapping("/attachment/{attachmentId}/download")
    @ApiOperation("下载社区附件（文件夹自动打包 ZIP）")
    public void downloadAttachment(@PathVariable Long attachmentId,
                                   HttpServletRequest request,
                                   HttpServletResponse response) {
        ForumAttachmentDownloadVO download;
        try {
            download = forumService.resolveAttachmentDownload(attachmentId, BaseContext.getCurrentId());
        } catch (com.star.exception.BusinessException e) {
            writeDownloadError(response, 400, e.getMessage());
            return;
        }
        try {
            if (!download.isArchive()) {
                BatchDownloadItemVO item = download.getItems().get(0);
                java.io.File physical = new java.io.File(item.getRealPath());
                RangeFileWriter.write(request, response, physical, download.getDownloadName(), false,
                        download.getFileMd5() == null ? null : "\"" + download.getFileMd5() + "\"");
                return;
            }

            response.reset();
            response.setContentType("application/zip");
            response.setHeader("Content-Disposition", "attachment; filename=\""
                    + java.net.URLEncoder.encode(download.getDownloadName(), "UTF-8") + "\"");
            Set<String> written = new HashSet<>();
            byte[] buffer = new byte[8192];
            try (ZipOutputStream zipOut = new ZipOutputStream(
                    new BufferedOutputStream(response.getOutputStream()))) {
                for (BatchDownloadItemVO item : download.getItems()) {
                    String entryName = safeZipEntry(item.getEntryName());
                    if (!written.add(entryName)) {
                        continue;
                    }
                    zipOut.putNextEntry(new ZipEntry(entryName));
                    if (!Boolean.TRUE.equals(item.getDirectory())) {
                        java.io.File physical = new java.io.File(item.getRealPath());
                        try (InputStream input = new FileInputStream(physical)) {
                            int read;
                            while ((read = input.read(buffer)) != -1) {
                                zipOut.write(buffer, 0, read);
                            }
                        }
                    }
                    zipOut.closeEntry();
                }
                zipOut.finish();
            }
        } catch (Exception e) {
            log.error("社区附件下载失败: attachmentId={}", attachmentId, e);
            if (!response.isCommitted()) {
                writeDownloadError(response, 500, "附件下载失败，请稍后重试");
            }
        }
    }

    private String safeZipEntry(String raw) {
        String value = raw == null ? "未命名资料" : raw.replace('\\', '/');
        while (value.startsWith("/")) {
            value = value.substring(1);
        }
        StringBuilder safe = new StringBuilder();
        for (String segment : value.split("/")) {
            if (segment.isEmpty() || ".".equals(segment) || "..".equals(segment)) {
                continue;
            }
            if (safe.length() > 0) {
                safe.append('/');
            }
            safe.append(segment);
        }
        if (value.endsWith("/")) {
            safe.append('/');
        }
        return safe.length() == 0 ? "未命名资料/" : safe.toString();
    }

    private void writeDownloadError(HttpServletResponse response, int status, String message) {
        if (response.isCommitted()) {
            return;
        }
        String safe = message == null ? "操作失败" : message.replace("\\", "\\\\").replace("\"", "\\\"");
        response.reset();
        response.setStatus(status);
        response.setCharacterEncoding("UTF-8");
        response.setContentType("application/json;charset=UTF-8");
        try {
            response.getWriter().write("{\"code\":0,\"msg\":\"" + safe + "\"}");
        } catch (Exception ignore) {
            log.warn("回写社区附件下载错误失败: {}", safe);
        }
    }
}
