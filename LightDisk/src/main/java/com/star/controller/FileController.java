package com.star.controller;

import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.star.common.Result;
import com.star.context.BaseContext;
import com.star.model.dto.BatchFileOperateDTO;
import com.star.model.dto.FileQueryDTO;
import com.star.model.dto.SaveFileContentDTO;
import com.star.model.vo.BatchDownloadItemVO;
import com.star.model.vo.DocPreviewVO;
import com.star.model.vo.FileContentVO;
import com.star.model.vo.FileListVO;
import com.star.model.vo.FileVersionVO;
import com.star.service.DocPreviewService;
import com.star.service.IFileService;
import com.star.service.ThumbnailService;
import com.star.utils.JwtUtils;
import com.star.utils.RangeFileWriter;
import io.swagger.annotations.Api;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;
import java.io.*;
import java.nio.file.Files;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

@Slf4j
@RestController
@RequestMapping("/api/file")
@RequiredArgsConstructor
@Api(tags = "文件管理接口")
public class FileController {

    private final IFileService fileService;
    private final DocPreviewService docPreviewService;
    private final ThumbnailService thumbnailService;
    private final com.star.service.IVideoTranscodeService videoTranscodeService;
    private final com.star.service.FileContentIndexPublisher fileContentIndexPublisher;

    /** 旧版 .doc 在线预览：后端 POI HWPF 解析后返回 HTML / 纯文本 */
    @GetMapping("/{fileId}/doc-preview")
    public Result<DocPreviewVO> docPreview(@PathVariable Long fileId) {
        Long userId = BaseContext.getCurrentId();
        return Result.success(docPreviewService.preview(fileId, userId));
    }

    /**
     * 图片缩略图：按物理文件 MD5 落盘缓存，未命中时用 Thumbnailator 生成。
     * 前端 {@code <img src>} 带不了请求头，因此沿用 token 查询参数（拦截器支持）。
     * 非图片 / 解码失败统一返回 404，由前端回落到通用图标。
     */
    @GetMapping("/thumbnail/{fileId}")
    public void thumbnail(@PathVariable Long fileId,
                          @RequestParam(value = "size", required = false) Integer size,
                          HttpServletResponse response) {
        try {
            Long userId = BaseContext.getCurrentId();
            String thumbnailPath = thumbnailService.resolveThumbnailPath(fileId, userId, size);
            if (thumbnailPath == null) {
                response.setStatus(404);
                return;
            }
            java.io.File thumbnailFile = new java.io.File(thumbnailPath);
            if (!thumbnailFile.exists()) {
                response.setStatus(404);
                return;
            }
            response.setContentType("image/jpeg");
            response.setContentLengthLong(thumbnailFile.length());
            // 缩略图内容由 MD5 决定，天然不可变，允许浏览器强缓存
            response.setHeader("Cache-Control", "private, max-age=604800");
            try (InputStream inputStream = new FileInputStream(thumbnailFile);
                 OutputStream outputStream = response.getOutputStream()) {
                byte[] buffer = new byte[8192];
                int bytesRead;
                while ((bytesRead = inputStream.read(buffer)) != -1) {
                    outputStream.write(buffer, 0, bytesRead);
                }
                outputStream.flush();
            }
        } catch (Exception e) {
            log.warn("读取缩略图失败: fileId={}, reason={}", fileId, e.getMessage());
            if (!response.isCommitted()) {
                response.setStatus(404);
            }
        }
    }

    /**
     * 音频内嵌封面：解析 ID3 APIC / FLAC PICTURE / MP4 covr，按物理文件 MD5 缓存为 jpg。
     * 与缩略图一样，前端 {@code <img src>} 带不了请求头，沿用 token 查询参数。
     * 无封面 / 解析失败统一返回 404，前端回落到通用音符图标。
     */
    @GetMapping("/audio-cover/{fileId}")
    public void audioCover(@PathVariable Long fileId,
                           @RequestParam(value = "size", required = false) Integer size,
                           HttpServletResponse response) {
        try {
            Long userId = BaseContext.getCurrentId();
            String coverPath = thumbnailService.resolveAudioCoverPath(fileId, userId, size);
            if (coverPath == null) {
                response.setStatus(404);
                return;
            }
            java.io.File coverFile = new java.io.File(coverPath);
            if (!coverFile.exists()) {
                response.setStatus(404);
                return;
            }
            response.setContentType("image/jpeg");
            response.setContentLengthLong(coverFile.length());
            response.setHeader("Cache-Control", "private, max-age=604800");
            try (InputStream inputStream = new FileInputStream(coverFile);
                 OutputStream outputStream = response.getOutputStream()) {
                byte[] buffer = new byte[8192];
                int bytesRead;
                while ((bytesRead = inputStream.read(buffer)) != -1) {
                    outputStream.write(buffer, 0, bytesRead);
                }
                outputStream.flush();
            }
        } catch (Exception e) {
            log.warn("读取音频封面失败: fileId={}, reason={}", fileId, e.getMessage());
            if (!response.isCommitted()) {
                response.setStatus(404);
            }
        }
    }

    @PostMapping("/upload")
    public Result<Long> upload(
            @RequestParam("file") MultipartFile file,
            @RequestParam(value = "folderId", required = false, defaultValue = "0") Long folderId,
            HttpServletRequest request) {

        Long userId = BaseContext.getCurrentId();
        Long fileId = fileService.uploadFile(file, folderId, userId);
        tryAutoTranscode(fileId, file.getOriginalFilename(), userId);
        return Result.success(fileId);
    }

    /**
     * 视频上传后自动投递转码任务（失败静默：转码是增强能力，不能影响上传主流程）。
     * 前端也可以通过 /api/video/{fileId}/transcode 手动触发/重试。
     */
    private void tryAutoTranscode(Long fileId, String fileName, Long userId) {
        try {
            String lower = fileName == null ? "" : fileName.toLowerCase();
            String[] exts = {".mp4", ".mov", ".mkv", ".avi", ".flv", ".wmv", ".webm", ".m4v", ".mpg", ".mpeg", ".ts"};
            for (String ext : exts) {
                if (lower.endsWith(ext)) {
                    videoTranscodeService.submit(fileId, userId);
                    return;
                }
            }
        } catch (Exception e) {
            log.warn("自动提交转码失败（不影响上传）: fileId={}, err={}", fileId, e.getMessage());
        }
    }

    /**
     * 文件下载。
     *
     * <p>支持 HTTP Range：带 {@code Range} 头时返回 206，用于下载工具/浏览器的断点续传；
     * 此时属于同一份文件的续传请求，不再重复累加下载次数与操作日志。</p>
     */
    @GetMapping("/download/{fileId}")
    public void download(@PathVariable Long fileId,
                         HttpServletRequest request,
                         HttpServletResponse response) {

        Long userId = BaseContext.getCurrentId();
        String rangeHeader = request.getHeader("Range");
        boolean ranged = rangeHeader != null && !rangeHeader.trim().isEmpty();

        String filePath;
        if (ranged) {
            filePath = fileService.resolveStorage(fileId, userId).getRealPath();
        } else {
            filePath = fileService.downloadFile(fileId, userId);
        }

        com.star.model.entity.File userFile = fileService.getById(fileId);
        String realFileName = userFile.getFileName();

        java.io.File file = new java.io.File(filePath);
        if (!file.exists()) {
            response.setStatus(404);
            return;
        }

        try {
            String etag = buildEtag(fileService.resolveStorage(fileId, userId).getFileMd5());
            RangeFileWriter.write(request, response, file, realFileName, false, etag);
        } catch (IOException e) {
            log.error("文件下载失败", e);
            if (!response.isCommitted()) {
                response.setStatus(500);
            }
        }
    }

    /** 内容寻址项目里物理文件 MD5 天然是内容的唯一标识，最适合做 ETag */
    private String buildEtag(String md5) {
        return (md5 == null || md5.isEmpty()) ? null : "\"" + md5 + "\"";
    }

    @PostMapping("/list") // 改用 Post 方便传复杂的 JSON，或者用 Get 配合 @ModelAttribute
    public Result<Page<FileListVO>> list(@RequestBody FileQueryDTO queryDTO) {
        Long userId = BaseContext.getCurrentId();
        // 因为涉及分页，建议返回 Mybatis-Plus 的 Page 对象或者自定义的分页 VO
        Page<FileListVO> pageData = fileService.getFileListAdvanced(queryDTO, userId);
        return Result.success(pageData);
    }

    /** 为当前用户已有的 TXT/DOC/DOCX 文件补建正文索引，重复执行安全。 */
    @PostMapping("/content-index/backfill")
    public Result<Integer> backfillContentIndex() {
        return Result.success(fileContentIndexPublisher.scheduleUserFiles(BaseContext.getCurrentId()));
    }

    // ==================== 批量操作 ====================

    /**
     * 批量下载：服务端把选中的文件（文件夹递归展开）打包成一个 zip 流返回。
     * 相比前端逐个下载，这里只建立一次 HTTP 连接，且天然保留目录层级。
     */
    @PostMapping("/batch-download")
    public void batchDownload(@RequestBody BatchFileOperateDTO dto,
                              HttpServletResponse response) {
        Long userId = BaseContext.getCurrentId();
        List<BatchDownloadItemVO> items;
        try {
            items = fileService.collectForBatchDownload(
                    dto == null ? null : dto.getFileIds(),
                    dto == null ? null : dto.getFolderIds(),
                    userId);
        } catch (com.star.exception.BusinessException e) {
            writeJsonError(response, 400, e.getMessage());
            return;
        } catch (Exception e) {
            log.error("批量下载准备失败", e);
            writeJsonError(response, 500, "打包失败，请稍后重试");
            return;
        }

        String zipName = "LightDisk_" + new java.text.SimpleDateFormat("yyyyMMdd_HHmmss").format(new java.util.Date()) + ".zip";
        try {
            response.reset();
            response.setContentType("application/zip");
            response.setHeader("Content-Disposition",
                    "attachment; filename=\"" + java.net.URLEncoder.encode(zipName, "UTF-8") + "\"");

            Set<String> written = new HashSet<>();
            byte[] buffer = new byte[8192];
            try (ZipOutputStream zipOut = new ZipOutputStream(new BufferedOutputStream(response.getOutputStream()))) {
                for (BatchDownloadItemVO item : items) {
                    java.io.File physical = new java.io.File(item.getRealPath());
                    if (!physical.exists()) {
                        continue;
                    }
                    String entryName = uniqueEntryName(item.getEntryName(), written);
                    zipOut.putNextEntry(new ZipEntry(entryName));
                    try (InputStream inputStream = new FileInputStream(physical)) {
                        int bytesRead;
                        while ((bytesRead = inputStream.read(buffer)) != -1) {
                            zipOut.write(buffer, 0, bytesRead);
                        }
                    }
                    zipOut.closeEntry();
                }
                zipOut.finish();
            }
        } catch (Exception e) {
            log.error("批量下载打包失败", e);
            if (!response.isCommitted()) {
                writeJsonError(response, 500, "打包失败，请稍后重试");
            }
        }
    }

    /** 批量移动：文件 + 文件夹一次性移动到目标目录 */
    @PutMapping("/batch/move")
    public Result<Integer> batchMove(@RequestBody BatchFileOperateDTO dto) {
        Long userId = BaseContext.getCurrentId();
        int moved = fileService.batchMove(
                dto == null ? null : dto.getFileIds(),
                dto == null ? null : dto.getFolderIds(),
                dto == null ? null : dto.getFolderId(),
                userId);
        return Result.success(moved);
    }

    private String uniqueEntryName(String entryName, Set<String> written) {
        String name = entryName == null || entryName.trim().isEmpty() ? "未命名文件" : entryName;
        if (written.add(name)) {
            return name;
        }
        String candidate = name;
        int index = 2;
        while (!written.add(candidate)) {
            int dot = name.lastIndexOf('.');
            candidate = dot > 0
                    ? name.substring(0, dot) + "(" + index + ")" + name.substring(dot)
                    : name + "(" + index + ")";
            index++;
        }
        return candidate;
    }

    private void writeJsonError(HttpServletResponse response, int status, String message) {
        if (response.isCommitted()) {
            return;
        }
        String safeMessage = message == null ? "操作失败" : message.replace("\\", "\\\\").replace("\"", "\\\"");
        response.reset();
        response.setStatus(status);
        response.setCharacterEncoding("UTF-8");
        response.setContentType("application/json;charset=UTF-8");
        try {
            response.getWriter().write("{\"code\":0,\"msg\":\"" + safeMessage + "\"}");
        } catch (Exception ignore) {
            log.warn("回写批量下载错误响应失败: {}", safeMessage);
        }
    }

    // ==================== 收藏 / 标签 ====================
    @PutMapping("/{fileId}/favorite")
    public Result<Boolean> toggleFavorite(@PathVariable Long fileId) {
        return Result.success(fileService.toggleFavorite(fileId, BaseContext.getCurrentId()));
    }

    @GetMapping("/tags")
    public Result<List<java.util.Map<String, Object>>> listTags() {
        return Result.success(fileService.listTags(BaseContext.getCurrentId()));
    }

    @PostMapping("/tags")
    public Result<java.util.Map<String, Object>> createTag(@RequestBody java.util.Map<String, String> body) {
        return Result.success(fileService.createTag(BaseContext.getCurrentId(),
                body.get("name"), body.get("color")));
    }

    @PutMapping("/tags/{tagId}")
    public Result<Void> updateTag(@PathVariable Long tagId, @RequestBody java.util.Map<String, String> body) {
        fileService.updateTag(tagId, BaseContext.getCurrentId(), body.get("name"), body.get("color"));
        return Result.success(null);
    }

    @DeleteMapping("/tags/{tagId}")
    public Result<Void> deleteTag(@PathVariable Long tagId) {
        fileService.deleteTag(tagId, BaseContext.getCurrentId());
        return Result.success(null);
    }

    /** 覆盖式设置文件标签：{ "tagIds": [1,2,3] } */
    @PostMapping("/{fileId}/tags")
    public Result<Void> setFileTags(@PathVariable Long fileId, @RequestBody java.util.Map<String, List<Long>> body) {
        fileService.setFileTags(fileId, BaseContext.getCurrentId(), body.get("tagIds"));
        return Result.success(null);
    }

    @DeleteMapping("/{fileId}")
    public Result<Void> delete(@PathVariable Long fileId,
                               HttpServletRequest request) {

        Long userId = BaseContext.getCurrentId();
        fileService.deleteFile(fileId, userId);
        return Result.success(null);
    }

    @PutMapping("/{fileId}/move")
    public Result<Void> moveToFolder(@PathVariable Long fileId,
                                     @RequestParam(value = "folderId", defaultValue = "0") Long folderId,
                                     HttpServletRequest request) {
        Long userId = BaseContext.getCurrentId();
        fileService.moveFileToFolder(fileId, folderId, userId);
        return Result.success(null);
    }

    /**
     * 重命名文件。
     *
     * <p>只修改当前用户 file 记录里的 file_name，存储位置与物理文件保持不变
     * —— 物理文件按 md5 寻址且被多用户共享，改名不能碰磁盘。</p>
     */
    @PutMapping("/{fileId}/rename")
    public Result<String> rename(@PathVariable Long fileId,
                                 @RequestBody java.util.Map<String, String> body) {
        Long userId = BaseContext.getCurrentId();
        String name = body == null ? null : body.get("name");
        return Result.success(fileService.renameFile(fileId, name, userId));
    }

    @DeleteMapping("/{fileId}/permanent")
    public Result<Void> permanentDelete(@PathVariable Long fileId,
                                        HttpServletRequest request) {
        Long userId = BaseContext.getCurrentId();
        fileService.permanentDeleteFile(fileId, userId);
        // 同步清理该文件的 HLS 转码产物（物理文件已删除，产物留着没意义）
        try {
            videoTranscodeService.purge(fileId);
        } catch (Exception e) {
            log.warn("清理转码产物失败: fileId={}, err={}", fileId, e.getMessage());
        }
        return Result.success(null);
    }

    @PutMapping("/{fileId}/restore")
    public Result<Void> restore(@PathVariable Long fileId,
                                HttpServletRequest request) {

        Long userId = BaseContext.getCurrentId();
        fileService.restoreFile(fileId, userId);
        return Result.success(null);
    }

    /**
     * 在线预览 / 音视频流式播放。
     *
     * <p>支持 HTTP Range：浏览器 video/audio 标签会先探测（无 Range）再按需拉取区间，
     * 拖动进度条时只请求目标偏移之后的数据，无需从头下载整个文件。</p>
     *
     * <p>该接口不累加下载次数、不写下载日志——预览不属于下载行为。</p>
     */
    @GetMapping("/preview/{fileId}")
    public void preview(@PathVariable Long fileId,
                         HttpServletRequest request,
                         HttpServletResponse response) {
        Long userId = BaseContext.getCurrentId();
        com.star.model.entity.StorageFile storage = fileService.resolveStorage(fileId, userId);

        com.star.model.entity.File userFile = fileService.getById(fileId);
        String realFileName = userFile.getFileName();

        java.io.File file = new java.io.File(storage.getRealPath());
        if (!file.exists()) {
            response.setStatus(404);
            return;
        }

        try {
            RangeFileWriter.write(request, response, file, realFileName, true,
                    buildEtag(storage.getFileMd5()));
        } catch (IOException e) {
            log.error("文件预览失败", e);
            if (!response.isCommitted()) {
                response.setStatus(500);
            }
        }
    }

    /** 在线编辑器：读取文本文件内容（txt/md/json/csv 等） */
    @GetMapping("/{fileId}/content")
    public Result<FileContentVO> getFileContent(@PathVariable Long fileId) {
        Long userId = BaseContext.getCurrentId();
        return Result.success(fileService.getFileContent(fileId, userId));
    }

    /** 在线编辑器：保存文本内容（写时复制 + 乐观锁，冲突时返回错误提示） */
    @PutMapping("/{fileId}/content")
    public Result<String> saveFileContent(@PathVariable Long fileId,
                                          @RequestBody SaveFileContentDTO dto) {
        Long userId = BaseContext.getCurrentId();
        return Result.success(fileService.saveFileContent(fileId, dto, userId));
    }

    /** 编辑器 P2：历史版本列表（新→旧，每文件最多保留 20 个） */
    @GetMapping("/{fileId}/versions")
    public Result<List<FileVersionVO>> listVersions(@PathVariable Long fileId) {
        Long userId = BaseContext.getCurrentId();
        return Result.success(fileService.listVersions(fileId, userId));
    }

    /** 编辑器 P2：预览某个历史版本的文本内容 */
    @GetMapping("/{fileId}/versions/{versionId}/content")
    public Result<FileContentVO> getVersionContent(@PathVariable Long fileId,
                                                   @PathVariable Long versionId) {
        Long userId = BaseContext.getCurrentId();
        return Result.success(fileService.getVersionContent(fileId, versionId, userId));
    }

    /** 编辑器 P2：回滚到指定版本（当前内容会先存为新版本，可再滚回来） */
    @PostMapping("/{fileId}/versions/{versionId}/rollback")
    public Result<String> rollbackVersion(@PathVariable Long fileId,
                                          @PathVariable Long versionId) {
        Long userId = BaseContext.getCurrentId();
        return Result.success(fileService.rollbackVersion(fileId, versionId, userId));
    }
}
