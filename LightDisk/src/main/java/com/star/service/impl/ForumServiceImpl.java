package com.star.service.impl;

import cn.hutool.core.util.StrUtil;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.star.exception.BusinessException;
import com.star.mapper.FileMapper;
import com.star.mapper.ForumAttachmentMapper;
import com.star.mapper.ForumAttachmentNodeMapper;
import com.star.mapper.ForumCommentMapper;
import com.star.mapper.ForumFavoriteMapper;
import com.star.mapper.ForumLikeMapper;
import com.star.mapper.ForumPostMapper;
import com.star.mapper.FolderMapper;
import com.star.mapper.StorageFileMapper;
import com.star.mapper.UserMapper;
import com.star.mapper.VipConfigMapper;
import com.star.model.bo.ForumStatBo;
import com.star.model.dto.ForumCommentDTO;
import com.star.model.dto.ForumPostCreateDTO;
import com.star.model.dto.ForumQueryDTO;
import com.star.model.entity.File;
import com.star.model.entity.ForumAttachment;
import com.star.model.entity.ForumAttachmentNode;
import com.star.model.entity.ForumComment;
import com.star.model.entity.ForumFavorite;
import com.star.model.entity.ForumLike;
import com.star.model.entity.ForumPost;
import com.star.model.entity.Folder;
import com.star.model.entity.StorageFile;
import com.star.model.entity.User;
import com.star.model.entity.VipConfig;
import com.star.model.vo.ForumAttachmentVO;
import com.star.model.vo.ForumAttachmentDownloadVO;
import com.star.model.vo.BatchDownloadItemVO;
import com.star.model.vo.ForumCommentVO;
import com.star.model.vo.ForumPostVO;
import com.star.service.ForumService;
import com.star.service.ForumStatService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

/**
 * 校园资料社区实现。
 *
 * <p>三条核心链路：</p>
 * <ol>
 *   <li><b>推荐流</b>：Redis 热榜 Top N → 画像加权重排 → 新帖保底插位 → 内存分页。
 *       有筛选/关键词/只看我的时直接走数据库分页，不参与推荐。</li>
 *   <li><b>计数</b>：全部委托 {@link ForumStatService}，Redis 承接写热点后异步回写。</li>
 *   <li><b>收藏转存</b>：附件走「新建 file 行指向同一 storage_file + ref_count 原子自增」，
 *       零字节拷贝；发帖时对附件做 pin（ref_count+1），删帖释放，避免源文件被删导致附件失效。</li>
 * </ol>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ForumServiceImpl implements ForumService {

    public static final String CATEGORY_DEFAULT = "其他";
    public static final String CATEGORY_HELP = "求助";

    private static final int TITLE_MAX = 120;
    private static final int CONTENT_MAX = 20000;
    private static final int COMMENT_MAX = 1000;
    private static final int ATTACHMENT_MAX = 20;
    private static final int FOLDER_FILE_MAX = 500;
    private static final int FOLDER_DEPTH_MAX = 20;
    private static final int RELATIVE_PATH_MAX = 1000;
    private static final String COMMUNITY_FOLDER_NAME = "社区收藏";
    /** 推荐池大小：热榜前 N 条参与重排 */
    private static final int HOT_POOL = 200;
    /** 新帖保底：48 小时内、最多插 3 条到 feed 头部 */
    private static final int FRESH_HOURS = 48;
    private static final int FRESH_MAX = 3;
    /** 画像命中分类的加权系数 */
    private static final double PROFILE_BOOST = 1.5d;
    private static final String KEY_PROFILE = "ld:forum:profile:";

    private final ForumPostMapper postMapper;
    private final ForumAttachmentMapper attachmentMapper;
    private final ForumAttachmentNodeMapper attachmentNodeMapper;
    private final ForumCommentMapper commentMapper;
    private final ForumLikeMapper likeMapper;
    private final ForumFavoriteMapper favoriteMapper;
    private final FileMapper fileMapper;
    private final FolderMapper folderMapper;
    private final StorageFileMapper storageFileMapper;
    private final UserMapper userMapper;
    private final VipConfigMapper vipConfigMapper;
    private final ForumStatService statService;
    private final StringRedisTemplate redis;

    // ==================== 发帖 ====================

    @Override
    @Transactional(rollbackFor = Exception.class)
    public Long createPost(ForumPostCreateDTO dto, Long userId) {
        if (dto == null) {
            throw new BusinessException("请求参数为空");
        }
        String title = dto.getTitle() == null ? "" : dto.getTitle().trim();
        if (title.isEmpty()) {
            throw new BusinessException("标题不能为空");
        }
        if (title.length() > TITLE_MAX) {
            throw new BusinessException("标题不能超过 " + TITLE_MAX + " 字");
        }
        String content = dto.getContent() == null ? "" : dto.getContent();
        if (content.length() > CONTENT_MAX) {
            throw new BusinessException("正文过长");
        }

        int postType = dto.getPostType() == null ? 0 : dto.getPostType();
        boolean supplement = postType == ForumPost.TYPE_SUPPLEMENT;
        Long originId = dto.getQuotePostId();
        ForumPost origin = null;
        if (supplement || originId != null) {
            origin = requireAlive(originId);
            if (supplement && Integer.valueOf(ForumPost.TYPE_SUPPLEMENT).equals(origin.getPostType())) {
                throw new BusinessException("请返回原帖补充资料");
            }
            if (!supplement) {
                postType = 2;
            }
        } else if (postType != 0 && postType != 1) {
            throw new BusinessException("帖子类型不正确或缺少原帖");
        }

        String category = supplement ? origin.getCategory() : StrUtil.trimToEmpty(dto.getCategory());
        String courseCode = supplement ? origin.getCourseCode() : dto.getCourseCode();
        if (StrUtil.isBlank(category)) {
            category = postType == 1 ? CATEGORY_HELP : CATEGORY_DEFAULT;
        }
        if (category.length() > 32) {
            throw new BusinessException("分类名称过长");
        }

        ForumPost post = new ForumPost();
        post.setUserId(userId);
        post.setTitle(title);
        post.setContent(content);
        post.setCategory(category);
        post.setCourseCode(StrUtil.isBlank(courseCode) ? null : courseCode.trim());
        post.setPostType(postType);
        post.setQuotePostId(originId);
        post.setStatus(1);
        post.setLikeCount(0);
        post.setCommentCount(0);
        post.setFavoriteCount(0);
        post.setViewCount(0);
        post.setCreatedAt(LocalDateTime.now());
        post.setUpdatedAt(LocalDateTime.now());
        postMapper.insert(post);

        LinkedHashSet<Long> fileIds = nonNullIds(dto.getFileIds());
        LinkedHashSet<Long> folderIds = collapseNestedFolders(nonNullIds(dto.getFolderIds()), userId);
        LinkedHashSet<Long> effectiveFileIds = new LinkedHashSet<>();
        for (Long fileId : fileIds) {
            File mine = fileMapper.selectById(fileId);
            if (mine == null || mine.getStatus() == null || mine.getStatus() != 1
                    || !userId.equals(mine.getUserId())) {
                throw new BusinessException("附件不存在或不属于你");
            }
            if (!isFolderCovered(mine.getFolderId(), folderIds, userId)) {
                effectiveFileIds.add(fileId);
            }
        }
        int attachmentCount = effectiveFileIds.size() + folderIds.size();
        if (supplement && attachmentCount == 0) {
            throw new BusinessException("请为补充资料添加文件或文件夹");
        }
        if (attachmentCount > ATTACHMENT_MAX) {
            throw new BusinessException("每篇帖子最多选择 " + ATTACHMENT_MAX + " 个顶层附件");
        }
        int order = 0;
        if (!effectiveFileIds.isEmpty()) {
            for (Long fileId : effectiveFileIds) {
                File mine = fileMapper.selectById(fileId);
                StorageFile storage = storageFileMapper.selectById(mine.getStorageId());
                if (storage == null) {
                    throw new BusinessException("附件物理文件缺失");
                }
                ForumAttachment att = new ForumAttachment();
                att.setPostId(post.getId());
                att.setItemType(ForumAttachment.TYPE_FILE);
                att.setFileId(mine.getId());
                att.setStorageId(storage.getId());
                att.setFileName(mine.getFileName());
                att.setFileSize(storage.getFileSize() == null ? 0L : storage.getFileSize());
                att.setFileType(storage.getFileExtension());
                att.setChildFileCount(0);
                att.setChildFolderCount(0);
                att.setSortOrder(order++);
                att.setCreatedAt(LocalDateTime.now());
                attachmentMapper.insert(att);
                pinStorage(storage.getId(), 1);
            }
        }
        for (Long folderId : folderIds) {
            Folder folder = requireOwnedFolder(folderId, userId);
            createFolderSnapshot(post.getId(), folder, userId, order++);
        }

        log.info("[社区] 用户 {} 发帖 {}（{}），文件 {} 个，文件夹 {} 个", userId, post.getId(), category,
                effectiveFileIds.size(), folderIds.size());
        return post.getId();
    }

    private LinkedHashSet<Long> nonNullIds(List<Long> ids) {
        LinkedHashSet<Long> result = new LinkedHashSet<>();
        if (ids != null) {
            for (Long id : ids) {
                if (id != null && id > 0) {
                    result.add(id);
                }
            }
        }
        return result;
    }

    /** 选择了父目录时忽略其下再次选择的子目录，避免快照和保存重复。 */
    private LinkedHashSet<Long> collapseNestedFolders(LinkedHashSet<Long> ids, Long userId) {
        LinkedHashSet<Long> result = new LinkedHashSet<>();
        for (Long id : ids) {
            Folder folder = requireOwnedFolder(id, userId);
            if (!isFolderCovered(folder.getParentId(), ids, userId)) {
                result.add(id);
            }
        }
        return result;
    }

    private boolean isFolderCovered(Long folderId, Set<Long> selectedFolderIds, Long userId) {
        Long current = folderId;
        int depth = 0;
        while (current != null && current > 0 && depth++ <= FOLDER_DEPTH_MAX) {
            if (selectedFolderIds.contains(current)) {
                return true;
            }
            Folder folder = folderMapper.selectById(current);
            if (folder == null || !userId.equals(folder.getUserId())) {
                return false;
            }
            current = folder.getParentId();
        }
        return false;
    }

    private Folder requireOwnedFolder(Long folderId, Long userId) {
        Folder folder = folderMapper.selectById(folderId);
        if (folder == null || !userId.equals(folder.getUserId())
                || !Integer.valueOf(0).equals(folder.getIsDeleted())) {
            throw new BusinessException("分享的文件夹不存在或不属于你");
        }
        return folder;
    }

    private void createFolderSnapshot(Long postId, Folder root, Long userId, int order) {
        ForumAttachment att = new ForumAttachment();
        att.setPostId(postId);
        att.setItemType(ForumAttachment.TYPE_FOLDER);
        att.setSourceFolderId(root.getId());
        att.setFileName(root.getFolderName());
        att.setFileSize(0L);
        att.setFileType("folder");
        att.setChildFileCount(0);
        att.setChildFolderCount(0);
        att.setSortOrder(order);
        att.setCreatedAt(LocalDateTime.now());
        attachmentMapper.insert(att);

        SnapshotState state = new SnapshotState();
        snapshotFolderChildren(att.getId(), root, userId, "", 0, state);
        att.setFileSize(state.totalBytes);
        att.setChildFileCount(state.fileCount);
        att.setChildFolderCount(state.folderCount);
        attachmentMapper.updateById(att);
    }

    private void snapshotFolderChildren(Long attachmentId, Folder folder, Long userId,
                                        String prefix, int depth, SnapshotState state) {
        if (depth > FOLDER_DEPTH_MAX) {
            throw new BusinessException("文件夹层级超过 " + FOLDER_DEPTH_MAX + " 层，请拆分后分享");
        }
        List<File> files = fileMapper.selectList(new LambdaQueryWrapper<File>()
                .eq(File::getUserId, userId)
                .eq(File::getFolderId, folder.getId())
                .eq(File::getStatus, 1)
                .orderByAsc(File::getFileName));
        for (File file : files) {
            if (++state.fileCount > FOLDER_FILE_MAX) {
                throw new BusinessException("单个分享文件夹最多包含 " + FOLDER_FILE_MAX + " 个文件，请拆分后分享");
            }
            StorageFile storage = storageFileMapper.selectById(file.getStorageId());
            if (storage == null) {
                throw new BusinessException("文件夹内存在物理文件缺失：" + file.getFileName());
            }
            String relativePath = checkedRelativePath(prefix + file.getFileName());
            ForumAttachmentNode node = new ForumAttachmentNode();
            node.setAttachmentId(attachmentId);
            node.setNodeType(ForumAttachmentNode.TYPE_FILE);
            node.setRelativePath(relativePath);
            node.setNodeName(file.getFileName());
            node.setStorageId(storage.getId());
            node.setFileSize(defaultLong(storage.getFileSize()));
            node.setSortOrder(state.order++);
            node.setCreatedAt(LocalDateTime.now());
            attachmentNodeMapper.insert(node);
            state.totalBytes = safeAdd(state.totalBytes, node.getFileSize());
            pinStorage(storage.getId(), 1);
        }

        List<Folder> children = folderMapper.selectList(new LambdaQueryWrapper<Folder>()
                .eq(Folder::getUserId, userId)
                .eq(Folder::getParentId, folder.getId())
                .eq(Folder::getIsDeleted, 0)
                .orderByAsc(Folder::getFolderName));
        for (Folder child : children) {
            String relativePath = checkedRelativePath(prefix + child.getFolderName());
            ForumAttachmentNode node = new ForumAttachmentNode();
            node.setAttachmentId(attachmentId);
            node.setNodeType(ForumAttachmentNode.TYPE_FOLDER);
            node.setRelativePath(relativePath);
            node.setNodeName(child.getFolderName());
            node.setFileSize(0L);
            node.setSortOrder(state.order++);
            node.setCreatedAt(LocalDateTime.now());
            attachmentNodeMapper.insert(node);
            state.folderCount++;
            snapshotFolderChildren(attachmentId, child, userId, relativePath + "/", depth + 1, state);
        }
    }

    private String checkedRelativePath(String value) {
        if (value == null || value.length() > RELATIVE_PATH_MAX) {
            throw new BusinessException("文件夹路径过长，请缩短目录或文件名称后再分享");
        }
        return value;
    }

    private void pinStorage(Long storageId, int count) {
        storageFileMapper.update(null, new UpdateWrapper<StorageFile>()
                .eq("id", storageId)
                .setSql("ref_count = ref_count + " + count));
    }

    private long safeAdd(long left, long right) {
        if (right > 0 && left > Long.MAX_VALUE - right) {
            throw new BusinessException("资料总大小异常");
        }
        return left + right;
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public void deletePost(Long postId, Long userId) {
        ForumPost post = postMapper.selectById(postId);
        if (post == null || post.getStatus() == null || post.getStatus() != 1) {
            throw new BusinessException("帖子不存在或已删除");
        }
        User user = userMapper.selectById(userId);
        boolean admin = user != null && user.getIsAdmin() != null && user.getIsAdmin() >= 1;
        if (!post.getUserId().equals(userId) && !admin) {
            throw new BusinessException("只能删除自己的帖子");
        }
        post.setStatus(0);
        post.setUpdatedAt(LocalDateTime.now());
        postMapper.updateById(post);

        // 释放发帖时 pin 住的物理文件引用
        List<ForumAttachment> atts = attachmentMapper.selectList(
                new LambdaQueryWrapper<ForumAttachment>().eq(ForumAttachment::getPostId, postId));
        releasePin(atts);
    }

    // ==================== 推荐流 ====================

    @Override
    public Page<ForumPostVO> feed(ForumQueryDTO dto, Long userId) {
        ForumQueryDTO query = dto == null ? new ForumQueryDTO() : dto;
        int pageNum = query.getPageNum() == null || query.getPageNum() < 1 ? 1 : query.getPageNum();
        int pageSize = query.getPageSize() == null ? 20 : Math.min(Math.max(query.getPageSize(), 1), 50);

        if (query.getSupplementToPostId() != null) {
            requireAlive(query.getSupplementToPostId());
            LambdaQueryWrapper<ForumPost> supplements = new LambdaQueryWrapper<ForumPost>()
                    .eq(ForumPost::getStatus, 1)
                    .eq(ForumPost::getPostType, ForumPost.TYPE_SUPPLEMENT)
                    .eq(ForumPost::getQuotePostId, query.getSupplementToPostId())
                    .orderByDesc(ForumPost::getId);
            return pageFromDb(supplements, userId, pageNum, pageSize);
        }

        boolean filtered = StrUtil.isNotBlank(query.getCategory())
                || query.getPostType() != null
                || StrUtil.isNotBlank(query.getKeyword())
                || Boolean.TRUE.equals(query.getOnlyMine());
        if (filtered) {
            return queryFromDb(query, userId, pageNum, pageSize);
        }

        List<Long> hotIds = statService.hotPostIds(HOT_POOL);
        if (hotIds.isEmpty()) {
            // 冷启动或 Redis 不可用：退化为按时间倒序
            return queryFromDb(query, userId, pageNum, pageSize);
        }

        Map<Long, ForumPost> byId = new HashMap<>();
        List<ForumPost> rows = postMapper.selectBatchIds(hotIds);
        for (ForumPost p : rows) {
            byId.put(p.getId(), p);
        }
        List<ForumPost> ordered = new ArrayList<>();
        int total = hotIds.size();
        List<Ranked> ranked = new ArrayList<>();
        Set<String> profile = profileCategories(userId);
        for (int i = 0; i < total; i++) {
            ForumPost p = byId.get(hotIds.get(i));
            if (p == null || p.getStatus() == null || p.getStatus() != 1) {
                continue;
            }
            // 排名越靠前基础分越高；命中画像分类再乘加权系数
            double base = total - i;
            boolean hit = p.getCategory() != null && profile.contains(p.getCategory());
            ranked.add(new Ranked(p, hit ? base * PROFILE_BOOST : base));
        }
        ranked.sort((a, b) -> Double.compare(b.score, a.score));
        for (Ranked r : ranked) {
            ordered.add(r.post);
        }

        // 新帖保底曝光：48 小时内、尚未进入热榜的帖子插到头部
        Set<Long> exists = new HashSet<>();
        for (ForumPost p : ordered) {
            exists.add(p.getId());
        }
        List<ForumPost> fresh = postMapper.selectList(new LambdaQueryWrapper<ForumPost>()
                .eq(ForumPost::getStatus, 1)
                .ge(ForumPost::getCreatedAt, LocalDateTime.now().minusHours(FRESH_HOURS))
                .orderByDesc(ForumPost::getCreatedAt)
                .last("limit " + (FRESH_MAX + exists.size())));
        List<ForumPost> toInsert = new ArrayList<>();
        for (ForumPost p : fresh) {
            if (!exists.contains(p.getId()) && toInsert.size() < FRESH_MAX) {
                toInsert.add(p);
            }
        }
        Collections.reverse(toInsert);
        for (ForumPost p : toInsert) {
            ordered.add(0, p);
            exists.add(p.getId());
        }

        // 兜底：未进热榜、也没抢到插位名额的帖子（新帖超员 / 超过48小时）按时间倒序补在尾部。
        // 没有这一步，插位名额只有 FRESH_MAX 个，多发的帖子在热榜重建前（最长5分钟）会凭空消失。
        List<ForumPost> rest = postMapper.selectList(new LambdaQueryWrapper<ForumPost>()
                .eq(ForumPost::getStatus, 1)
                .notIn(!exists.isEmpty(), ForumPost::getId, exists)
                .orderByDesc(ForumPost::getCreatedAt)
                .last("limit 500"));
        ordered.addAll(rest);

        int from = (pageNum - 1) * pageSize;
        List<ForumPost> slice = from >= ordered.size()
                ? new ArrayList<ForumPost>()
                : ordered.subList(from, Math.min(from + pageSize, ordered.size()));

        Page<ForumPostVO> page = new Page<>(pageNum, pageSize);
        page.setTotal(ordered.size());
        page.setRecords(toVOList(slice, userId, false));
        return page;
    }

    private Page<ForumPostVO> queryFromDb(ForumQueryDTO query, Long userId, int pageNum, int pageSize) {
        LambdaQueryWrapper<ForumPost> w = new LambdaQueryWrapper<ForumPost>()
                .eq(ForumPost::getStatus, 1);
        if (StrUtil.isNotBlank(query.getCategory())) {
            w.eq(ForumPost::getCategory, query.getCategory().trim());
        }
        if (query.getPostType() != null) {
            w.eq(ForumPost::getPostType, query.getPostType());
        }
        if (Boolean.TRUE.equals(query.getOnlyMine())) {
            w.eq(ForumPost::getUserId, userId);
        }
        if (StrUtil.isNotBlank(query.getKeyword())) {
            String kw = query.getKeyword().trim();
            w.and(x -> x.like(ForumPost::getTitle, kw).or().like(ForumPost::getContent, kw));
        }
        w.orderByDesc(ForumPost::getCreatedAt);

        return pageFromDb(w, userId, pageNum, pageSize);
    }

    private Page<ForumPostVO> pageFromDb(LambdaQueryWrapper<ForumPost> wrapper, Long userId,
                                       int pageNum, int pageSize) {
        Page<ForumPost> raw = postMapper.selectPage(new Page<>(pageNum, pageSize), wrapper);
        Page<ForumPostVO> page = new Page<>(pageNum, pageSize);
        page.setTotal(raw.getTotal());
        page.setRecords(toVOList(raw.getRecords(), userId, false));
        return page;
    }

    // ==================== 详情 ====================

    @Override
    public ForumPostVO detail(Long postId, Long userId) {
        ForumPost post = postMapper.selectById(postId);
        if (post == null || post.getStatus() == null || post.getStatus() != 1) {
            throw new BusinessException("帖子不存在或已删除");
        }
        statService.incrView(postId, 1);
        List<ForumPostVO> vos = toVOList(Collections.singletonList(post), userId, true);
        return vos.isEmpty() ? null : vos.get(0);
    }

    // ==================== 评论 ====================

    @Override
    public Page<ForumCommentVO> listComments(ForumQueryDTO dto, Long userId) {
        if (dto == null || dto.getPostId() == null) {
            throw new BusinessException("缺少帖子ID");
        }
        int pageNum = dto.getPageNum() == null || dto.getPageNum() < 1 ? 1 : dto.getPageNum();
        int pageSize = dto.getPageSize() == null ? 20 : Math.min(Math.max(dto.getPageSize(), 1), 100);

        Page<ForumComment> raw = commentMapper.selectPage(new Page<>(pageNum, pageSize),
                new LambdaQueryWrapper<ForumComment>()
                        .eq(ForumComment::getPostId, dto.getPostId())
                        .eq(ForumComment::getStatus, 1)
                        .orderByAsc(ForumComment::getCreatedAt));

        List<ForumComment> rows = raw.getRecords();
        Page<ForumCommentVO> page = new Page<>(pageNum, pageSize);
        page.setTotal(raw.getTotal());
        if (rows.isEmpty()) {
            page.setRecords(new ArrayList<ForumCommentVO>());
            return page;
        }

        Set<Long> userIds = new HashSet<>();
        Set<Long> parentIds = new HashSet<>();
        for (ForumComment c : rows) {
            userIds.add(c.getUserId());
            if (c.getParentId() != null && c.getParentId() > 0) {
                parentIds.add(c.getParentId());
            }
        }
        Map<Long, String> nameMap = loadUserNames(userIds);
        Map<Long, Long> parentAuthor = new HashMap<>();
        if (!parentIds.isEmpty()) {
            List<ForumComment> parents = commentMapper.selectBatchIds(parentIds);
            for (ForumComment p : parents) {
                parentAuthor.put(p.getId(), p.getUserId());
            }
            userIds.addAll(parentAuthor.values());
            nameMap = loadUserNames(userIds);
        }

        List<ForumCommentVO> vos = new ArrayList<>(rows.size());
        for (ForumComment c : rows) {
            ForumCommentVO vo = new ForumCommentVO();
            vo.setId(c.getId());
            vo.setPostId(c.getPostId());
            vo.setUserId(c.getUserId());
            vo.setAuthorName(nameMap.getOrDefault(c.getUserId(), "已注销用户"));
            vo.setParentId(c.getParentId() == null ? 0L : c.getParentId());
            Long pa = parentAuthor.get(c.getParentId());
            if (pa != null) {
                vo.setReplyToName(nameMap.getOrDefault(pa, "已注销用户"));
            }
            vo.setContent(c.getContent());
            vo.setMine(userId != null && userId.equals(c.getUserId()));
            vo.setCreatedAt(c.getCreatedAt());
            vos.add(vo);
        }
        page.setRecords(vos);
        return page;
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public ForumCommentVO addComment(ForumCommentDTO dto, Long userId) {
        if (dto == null || dto.getPostId() == null) {
            throw new BusinessException("缺少帖子ID");
        }
        String content = dto.getContent() == null ? "" : dto.getContent().trim();
        if (content.isEmpty()) {
            throw new BusinessException("评论内容不能为空");
        }
        if (content.length() > COMMENT_MAX) {
            throw new BusinessException("评论过长");
        }
        ForumPost post = postMapper.selectById(dto.getPostId());
        if (post == null || post.getStatus() == null || post.getStatus() != 1) {
            throw new BusinessException("帖子不存在或已删除");
        }

        long parentId = dto.getParentId() == null ? 0L : dto.getParentId();
        if (parentId > 0) {
            ForumComment parent = commentMapper.selectById(parentId);
            if (parent == null || parent.getStatus() == null || parent.getStatus() != 1
                    || !dto.getPostId().equals(parent.getPostId())) {
                throw new BusinessException("回复的评论不存在");
            }
            // 只做两层：回复的回复也挂到一级评论下，避免无限嵌套
            if (parent.getParentId() != null && parent.getParentId() > 0) {
                parentId = parent.getParentId();
            }
        }

        ForumComment c = new ForumComment();
        c.setPostId(dto.getPostId());
        c.setUserId(userId);
        c.setParentId(parentId);
        c.setContent(content);
        c.setStatus(1);
        c.setCreatedAt(LocalDateTime.now());
        commentMapper.insert(c);
        statService.incrComment(dto.getPostId(), 1);

        ForumCommentVO vo = new ForumCommentVO();
        vo.setId(c.getId());
        vo.setPostId(c.getPostId());
        vo.setUserId(userId);
        vo.setAuthorName(loadUserNames(Collections.singleton(userId)).getOrDefault(userId, "我"));
        vo.setParentId(parentId);
        vo.setContent(content);
        vo.setMine(true);
        vo.setCreatedAt(c.getCreatedAt());
        return vo;
    }

    // ==================== 点赞 / 收藏转存 ====================

    @Override
    @Transactional(rollbackFor = Exception.class)
    public boolean toggleLike(Long postId, Long userId) {
        ForumPost post = requireAlive(postId);
        ForumLike exist = likeMapper.selectOne(new LambdaQueryWrapper<ForumLike>()
                .eq(ForumLike::getPostId, postId)
                .eq(ForumLike::getUserId, userId));
        if (exist != null) {
            likeMapper.deleteById(exist.getId());
            statService.incrLike(post.getId(), -1);
            return false;
        }
        ForumLike like = new ForumLike();
        like.setPostId(postId);
        like.setUserId(userId);
        like.setCreatedAt(LocalDateTime.now());
        try {
            likeMapper.insert(like);
        } catch (org.springframework.dao.DuplicateKeyException e) {
            // 并发重复点赞：唯一键已经挡住，计数不再 +1
            return true;
        }
        statService.incrLike(post.getId(), 1);
        return true;
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public Long toggleFavorite(Long postId, Long userId) {
        ForumPost post = requireAlive(postId);
        User lockedUser = userMapper.selectByIdForUpdate(userId);
        if (lockedUser == null || !Integer.valueOf(1).equals(lockedUser.getStatus())) {
            throw new BusinessException("用户不存在或已禁用");
        }

        ForumFavorite exist = findFavorite(postId, userId);
        if (exist != null) {
            // 取消收藏只删收藏关系；已转存的文件属于用户网盘资产，不擅自回收
            favoriteMapper.deleteById(exist.getId());
            statService.incrFavorite(post.getId(), -1);
            evictProfile(userId);
            return null;
        }

        List<ForumAttachment> atts = attachmentMapper.selectList(
                new LambdaQueryWrapper<ForumAttachment>()
                        .eq(ForumAttachment::getPostId, postId)
                        .orderByAsc(ForumAttachment::getSortOrder));

        long requiredBytes = 0L;
        for (ForumAttachment att : atts) {
            requiredBytes = safeAdd(requiredBytes, defaultLong(att.getFileSize()));
        }
        verifyCapacity(lockedUser, requiredBytes);

        ForumFavorite fav = new ForumFavorite();
        fav.setPostId(postId);
        fav.setUserId(userId);
        fav.setCreatedAt(LocalDateTime.now());

        Long packageFolderId = null;
        List<Long> newFileIds = new ArrayList<>();
        if (!atts.isEmpty()) {
            Folder communityRoot = findOrCreateFolder(userId, 0L, COMMUNITY_FOLDER_NAME, false);
            Folder packageFolder = createUniqueFolder(userId, communityRoot, post.getTitle());
            packageFolderId = packageFolder.getId();
            for (ForumAttachment att : atts) {
                int itemType = att.getItemType() == null ? ForumAttachment.TYPE_FILE : att.getItemType();
                if (itemType == ForumAttachment.TYPE_FOLDER) {
                    restoreFolderAttachment(att, userId, packageFolder, newFileIds);
                } else {
                    StorageFile storage = requireAttachmentStorage(att);
                    String name = uniqueItemName(userId, packageFolder.getId(), att.getFileName(), false);
                    newFileIds.add(createSavedFile(userId, packageFolder.getId(), name, storage));
                }
            }
            fav.setSavedFolderId(packageFolderId);
            // 新版可通过 saved_folder_id 管理整个资料包，无需把最多 500 个 ID 塞进 VARCHAR。
            fav.setFileIds(null);
        }
        favoriteMapper.insert(fav);

        if (requiredBytes > 0) {
            userMapper.update(null, new UpdateWrapper<User>()
                    .eq("id", userId)
                    .setSql("used_space = used_space + " + requiredBytes));
        }
        statService.incrFavorite(post.getId(), 1);
        evictProfile(userId);
        log.info("[社区] 用户 {} 收藏帖子 {}，保存目录 {}，转存 {} 个文件，共 {} 字节",
                userId, postId, packageFolderId, newFileIds.size(), requiredBytes);
        return packageFolderId;
    }

    private ForumFavorite findFavorite(Long postId, Long userId) {
        return favoriteMapper.selectOne(new LambdaQueryWrapper<ForumFavorite>()
                .eq(ForumFavorite::getPostId, postId)
                .eq(ForumFavorite::getUserId, userId));
    }

    private void verifyCapacity(User user, long requiredBytes) {
        VipConfig config = vipConfigMapper.selectById(user.getRole() == null ? 0 : user.getRole());
        if (config == null || config.getMaxSpace() == null) {
            throw new BusinessException("未找到当前用户的容量配置");
        }
        long used = defaultLong(user.getUsedSpace());
        long max = config.getMaxSpace();
        long remaining = Math.max(max - used, 0L);
        if (requiredBytes > remaining) {
            long shortage = requiredBytes - remaining;
            throw new BusinessException("保存失败：资料共 " + readableBytes(requiredBytes)
                    + "，剩余空间 " + readableBytes(remaining)
                    + "，还差 " + readableBytes(shortage));
        }
    }

    private Folder findOrCreateFolder(Long userId, Long parentId, String rawName, boolean unique) {
        String name = normalizeFolderName(rawName);
        Folder existing = folderMapper.selectOne(new LambdaQueryWrapper<Folder>()
                .eq(Folder::getUserId, userId)
                .eq(Folder::getParentId, parentId)
                .eq(Folder::getFolderName, name)
                .eq(Folder::getIsDeleted, 0)
                .last("limit 1"));
        if (existing != null && !unique) {
            return existing;
        }
        if (!unique) {
            Long sameNameFile = fileMapper.selectCount(new LambdaQueryWrapper<File>()
                    .eq(File::getUserId, userId)
                    .eq(File::getFolderId, parentId)
                    .eq(File::getFileName, name)
                    .eq(File::getStatus, 1));
            if (sameNameFile != null && sameNameFile > 0) {
                throw new BusinessException("保存失败：网盘根目录已有名为“" + name + "”的文件，请先重命名后重试");
            }
        }
        if (unique) {
            name = uniqueItemName(userId, parentId, name, true);
        }
        Folder parent = parentId == null || parentId == 0L ? null : folderMapper.selectById(parentId);
        Folder folder = new Folder();
        folder.setFolderName(name);
        folder.setParentId(parentId == null ? 0L : parentId);
        folder.setUserId(userId);
        folder.setIsDeleted(0);
        folder.setCreatedAt(LocalDateTime.now());
        folder.setPath(parent == null ? "/" + name + "/" : parent.getPath() + name + "/");
        folderMapper.insert(folder);
        return folder;
    }

    private Folder createUniqueFolder(Long userId, Folder parent, String name) {
        return findOrCreateFolder(userId, parent.getId(), name, true);
    }

    private void restoreFolderAttachment(ForumAttachment att, Long userId, Folder packageFolder,
                                         List<Long> newFileIds) {
        Folder attachmentRoot = createUniqueFolder(userId, packageFolder, att.getFileName());
        List<ForumAttachmentNode> nodes = attachmentNodeMapper.selectList(
                new LambdaQueryWrapper<ForumAttachmentNode>()
                        .eq(ForumAttachmentNode::getAttachmentId, att.getId())
                        .orderByAsc(ForumAttachmentNode::getSortOrder));
        Map<String, Folder> foldersByPath = new HashMap<>();
        foldersByPath.put("", attachmentRoot);
        for (ForumAttachmentNode node : nodes) {
            String relativePath = normalizeRelativePath(node.getRelativePath());
            if (Integer.valueOf(ForumAttachmentNode.TYPE_FOLDER).equals(node.getNodeType())) {
                String parentPath = parentRelativePath(relativePath);
                Folder parent = foldersByPath.get(parentPath);
                if (parent == null) {
                    throw new BusinessException("分享快照目录结构不完整，请联系管理员");
                }
                Folder created = createUniqueFolder(userId, parent, node.getNodeName());
                foldersByPath.put(relativePath, created);
            } else if (Integer.valueOf(ForumAttachmentNode.TYPE_FILE).equals(node.getNodeType())) {
                String parentPath = parentRelativePath(relativePath);
                Folder parent = foldersByPath.get(parentPath);
                if (parent == null) {
                    throw new BusinessException("分享快照目录结构不完整，请联系管理员");
                }
                StorageFile storage = requireStorage(node.getStorageId(), node.getNodeName());
                String name = uniqueItemName(userId, parent.getId(), node.getNodeName(), false);
                newFileIds.add(createSavedFile(userId, parent.getId(), name, storage));
            }
        }
    }

    private Long createSavedFile(Long userId, Long folderId, String name, StorageFile storage) {
        File target = new File();
        target.setFileName(name);
        target.setStorageId(storage.getId());
        target.setUserId(userId);
        target.setFolderId(folderId);
        target.setDownloadCount(0);
        target.setStatus(1);
        target.setCreatedAt(LocalDateTime.now());
        target.setUpdatedAt(LocalDateTime.now());
        fileMapper.insert(target);
        pinStorage(storage.getId(), 1);
        return target.getId();
    }

    private String uniqueItemName(Long userId, Long parentId, String rawName, boolean folder) {
        String name = folder ? normalizeFolderName(rawName) : normalizeFileName(rawName);
        String base = name;
        String ext = "";
        int dot = folder ? -1 : name.lastIndexOf('.');
        if (dot > 0 && dot < name.length() - 1) {
            base = name.substring(0, dot);
            ext = name.substring(dot);
        }
        String candidate = name;
        for (int i = 1; i <= 9999; i++) {
            if (!itemNameExists(userId, parentId, candidate)) {
                return candidate;
            }
            candidate = base + "(" + i + ")" + ext;
        }
        return base + "(" + System.currentTimeMillis() + ")" + ext;
    }

    private boolean itemNameExists(Long userId, Long parentId, String name) {
        Long fileCount = fileMapper.selectCount(new LambdaQueryWrapper<File>()
                .eq(File::getUserId, userId)
                .eq(File::getFolderId, parentId)
                .eq(File::getFileName, name)
                .eq(File::getStatus, 1));
        if (fileCount != null && fileCount > 0) {
            return true;
        }
        Long folderCount = folderMapper.selectCount(new LambdaQueryWrapper<Folder>()
                .eq(Folder::getUserId, userId)
                .eq(Folder::getParentId, parentId)
                .eq(Folder::getFolderName, name)
                .eq(Folder::getIsDeleted, 0));
        return folderCount != null && folderCount > 0;
    }

    private String normalizeFolderName(String rawName) {
        String name = StrUtil.isBlank(rawName) ? "未命名资料" : rawName.trim();
        name = name.replace('/', '_').replace('\\', '_').replaceAll("[\\x00-\\x1F\\x7F]", "_");
        if (".".equals(name) || "..".equals(name)) {
            name = "未命名资料";
        }
        return name.length() <= 100 ? name : name.substring(0, 100);
    }

    private String normalizeFileName(String rawName) {
        String name = StrUtil.isBlank(rawName) ? "未命名文件" : rawName.trim();
        name = name.replace('/', '_').replace('\\', '_').replaceAll("[\\x00-\\x1F\\x7F]", "_");
        return name.length() <= 255 ? name : name.substring(0, 255);
    }

    private String normalizeRelativePath(String path) {
        if (StrUtil.isBlank(path)) {
            throw new BusinessException("分享快照路径为空，请联系管理员");
        }
        String normalized = path.replace('\\', '/');
        if (normalized.startsWith("/") || normalized.contains("../") || normalized.equals("..")) {
            throw new BusinessException("分享快照路径非法，请联系管理员");
        }
        return normalized;
    }

    private String parentRelativePath(String path) {
        int slash = path.lastIndexOf('/');
        return slash < 0 ? "" : path.substring(0, slash);
    }

    private StorageFile requireAttachmentStorage(ForumAttachment att) {
        Long storageId = att.getStorageId();
        if (storageId == null && att.getFileId() != null) {
            File legacy = fileMapper.selectById(att.getFileId());
            storageId = legacy == null ? null : legacy.getStorageId();
        }
        return requireStorage(storageId, att.getFileName());
    }

    private StorageFile requireStorage(Long storageId, String displayName) {
        StorageFile storage = storageId == null ? null : storageFileMapper.selectById(storageId);
        if (storage == null || StrUtil.isBlank(storage.getRealPath())
                || !new java.io.File(storage.getRealPath()).exists()) {
            throw new BusinessException("资料文件已损坏或丢失：" + normalizeFileName(displayName));
        }
        return storage;
    }

    private String readableBytes(long bytes) {
        if (bytes < 1024) {
            return bytes + " B";
        }
        String[] units = {"KB", "MB", "GB", "TB"};
        double value = bytes;
        int unit = -1;
        do {
            value /= 1024D;
            unit++;
        } while (value >= 1024D && unit < units.length - 1);
        return String.format(java.util.Locale.ROOT, "%.2f %s", value, units[unit]);
    }

    // ==================== 内部工具 ====================

    private ForumPost requireAlive(Long postId) {
        if (postId == null) {
            throw new BusinessException("缺少帖子ID");
        }
        ForumPost post = postMapper.selectById(postId);
        if (post == null || post.getStatus() == null || post.getStatus() != 1) {
            throw new BusinessException("帖子不存在或已删除");
        }
        return post;
    }

    @Override
    public ForumAttachmentDownloadVO resolveAttachmentDownload(Long attachmentId, Long userId) {
        if (attachmentId == null) {
            throw new BusinessException("缺少附件ID");
        }
        ForumAttachment att = attachmentMapper.selectById(attachmentId);
        if (att == null) {
            throw new BusinessException("附件不存在");
        }
        requireAlive(att.getPostId());

        ForumAttachmentDownloadVO result = new ForumAttachmentDownloadVO();
        int itemType = att.getItemType() == null ? ForumAttachment.TYPE_FILE : att.getItemType();
        if (itemType == ForumAttachment.TYPE_FILE) {
            StorageFile storage = requireAttachmentStorage(att);
            result.setDownloadName(normalizeFileName(att.getFileName()));
            result.setArchive(false);
            result.setFileMd5(storage.getFileMd5());
            result.getItems().add(downloadItem(result.getDownloadName(), storage, false));
            return result;
        }

        String rootName = normalizeFolderName(att.getFileName());
        result.setDownloadName(rootName + ".zip");
        result.setArchive(true);
        List<ForumAttachmentNode> nodes = attachmentNodeMapper.selectList(
                new LambdaQueryWrapper<ForumAttachmentNode>()
                        .eq(ForumAttachmentNode::getAttachmentId, att.getId())
                        .orderByAsc(ForumAttachmentNode::getSortOrder));
        for (ForumAttachmentNode node : nodes) {
            String relativePath = normalizeRelativePath(node.getRelativePath());
            String entryName = rootName + "/" + relativePath;
            if (Integer.valueOf(ForumAttachmentNode.TYPE_FOLDER).equals(node.getNodeType())) {
                BatchDownloadItemVO item = new BatchDownloadItemVO();
                item.setEntryName(entryName + "/");
                item.setSize(0L);
                item.setDirectory(true);
                result.getItems().add(item);
            } else if (Integer.valueOf(ForumAttachmentNode.TYPE_FILE).equals(node.getNodeType())) {
                StorageFile storage = requireStorage(node.getStorageId(), node.getNodeName());
                result.getItems().add(downloadItem(entryName, storage, false));
            }
        }
        if (nodes.isEmpty()) {
            BatchDownloadItemVO root = new BatchDownloadItemVO();
            root.setEntryName(rootName + "/");
            root.setSize(0L);
            root.setDirectory(true);
            result.getItems().add(root);
        }
        return result;
    }

    private BatchDownloadItemVO downloadItem(String entryName, StorageFile storage, boolean directory) {
        BatchDownloadItemVO item = new BatchDownloadItemVO();
        item.setEntryName(entryName);
        item.setRealPath(storage.getRealPath());
        item.setSize(defaultLong(storage.getFileSize()));
        item.setDirectory(directory);
        return item;
    }

    private void releasePin(List<ForumAttachment> atts) {
        if (atts == null || atts.isEmpty()) {
            return;
        }
        Map<Long, Integer> counts = new HashMap<>();
        List<Long> folderAttachmentIds = new ArrayList<>();
        for (ForumAttachment a : atts) {
            int itemType = a.getItemType() == null ? ForumAttachment.TYPE_FILE : a.getItemType();
            if (itemType == ForumAttachment.TYPE_FOLDER) {
                folderAttachmentIds.add(a.getId());
                continue;
            }
            Long storageId = a.getStorageId();
            if (storageId == null && a.getFileId() != null) {
                File legacy = fileMapper.selectById(a.getFileId());
                storageId = legacy == null ? null : legacy.getStorageId();
            }
            if (storageId != null) {
                counts.put(storageId, counts.getOrDefault(storageId, 0) + 1);
            }
        }
        if (!folderAttachmentIds.isEmpty()) {
            List<ForumAttachmentNode> nodes = attachmentNodeMapper.selectList(
                    new LambdaQueryWrapper<ForumAttachmentNode>()
                            .in(ForumAttachmentNode::getAttachmentId, folderAttachmentIds)
                            .eq(ForumAttachmentNode::getNodeType, ForumAttachmentNode.TYPE_FILE));
            for (ForumAttachmentNode node : nodes) {
                if (node.getStorageId() != null) {
                    counts.put(node.getStorageId(), counts.getOrDefault(node.getStorageId(), 0) + 1);
                }
            }
        }
        for (Map.Entry<Long, Integer> entry : counts.entrySet()) {
            storageFileMapper.update(null, new UpdateWrapper<StorageFile>()
                    .eq("id", entry.getKey())
                    .setSql("ref_count = GREATEST(ref_count - " + entry.getValue() + ", 0)"));
        }
    }

    /** 用户画像：最近收藏帖子的 Top3 分类，Redis 缓存 10 分钟 */
    private Set<String> profileCategories(Long userId) {
        Set<String> result = new HashSet<>();
        if (userId == null) {
            return result;
        }
        String key = KEY_PROFILE + userId;
        try {
            Set<String> cached = redis.opsForSet().members(key);
            if (cached != null && !cached.isEmpty()) {
                return cached;
            }
        } catch (Exception ignore) {
            // 缓存不可用不影响主流程
        }
        List<ForumFavorite> favs = favoriteMapper.selectList(new LambdaQueryWrapper<ForumFavorite>()
                .eq(ForumFavorite::getUserId, userId)
                .orderByDesc(ForumFavorite::getCreatedAt)
                .last("limit 200"));
        if (!favs.isEmpty()) {
            List<Long> pids = new ArrayList<>();
            for (ForumFavorite f : favs) {
                pids.add(f.getPostId());
            }
            List<ForumPost> posts = postMapper.selectBatchIds(pids);
            Map<String, Integer> counter = new HashMap<>();
            for (ForumPost p : posts) {
                if (p.getCategory() == null) {
                    continue;
                }
                counter.put(p.getCategory(), counter.getOrDefault(p.getCategory(), 0) + 1);
            }
            List<Map.Entry<String, Integer>> sorted = new ArrayList<>(counter.entrySet());
            sorted.sort((a, b) -> b.getValue() - a.getValue());
            for (int i = 0; i < Math.min(3, sorted.size()); i++) {
                result.add(sorted.get(i).getKey());
            }
        }
        if (!result.isEmpty()) {
            try {
                redis.opsForSet().add(key, result.toArray(new String[0]));
                redis.expire(key, 600, TimeUnit.SECONDS);
            } catch (Exception ignore) {
                // ignore
            }
        }
        return result;
    }

    private void evictProfile(Long userId) {
        try {
            redis.delete(KEY_PROFILE + userId);
        } catch (Exception ignore) {
            // ignore
        }
    }

    private Map<Long, String> loadUserNames(Set<Long> userIds) {
        Map<Long, String> map = new HashMap<>();
        if (userIds == null || userIds.isEmpty()) {
            return map;
        }
        List<User> users = userMapper.selectBatchIds(userIds);
        for (User u : users) {
            map.put(u.getId(), u.getUsername());
        }
        return map;
    }

    private List<ForumPostVO> toVOList(List<ForumPost> posts, Long userId, boolean withDetail) {
        List<ForumPostVO> vos = new ArrayList<>();
        if (posts == null || posts.isEmpty()) {
            return vos;
        }
        List<Long> ids = new ArrayList<>();
        Set<Long> authorIds = new HashSet<>();
        Set<Long> quoteIds = new HashSet<>();
        for (ForumPost p : posts) {
            ids.add(p.getId());
            authorIds.add(p.getUserId());
            if (p.getQuotePostId() != null) {
                quoteIds.add(p.getQuotePostId());
            }
        }

        Map<Long, String> nameMap = loadUserNames(authorIds);
        Map<Long, String> quoteTitles = new HashMap<>();
        if (!quoteIds.isEmpty()) {
            List<ForumPost> quotes = postMapper.selectBatchIds(quoteIds);
            for (ForumPost q : quotes) {
                if (Integer.valueOf(1).equals(q.getStatus())) {
                    quoteTitles.put(q.getId(), q.getTitle());
                }
            }
        }

        Set<Long> liked = new HashSet<>();
        Set<Long> favorited = new HashSet<>();
        if (userId != null) {
            List<ForumLike> likes = likeMapper.selectList(new LambdaQueryWrapper<ForumLike>()
                    .eq(ForumLike::getUserId, userId)
                    .in(ForumLike::getPostId, ids));
            for (ForumLike l : likes) {
                liked.add(l.getPostId());
            }
            List<ForumFavorite> favs = favoriteMapper.selectList(new LambdaQueryWrapper<ForumFavorite>()
                    .eq(ForumFavorite::getUserId, userId)
                    .in(ForumFavorite::getPostId, ids));
            for (ForumFavorite f : favs) {
                favorited.add(f.getPostId());
            }
        }

        Map<Long, List<ForumAttachment>> attMap = new HashMap<>();
        List<ForumAttachment> atts = attachmentMapper.selectList(new LambdaQueryWrapper<ForumAttachment>()
                .in(ForumAttachment::getPostId, ids)
                .orderByAsc(ForumAttachment::getSortOrder));
        for (ForumAttachment a : atts) {
            attMap.computeIfAbsent(a.getPostId(), k -> new ArrayList<>()).add(a);
        }

        Map<Long, ForumStatBo> stats = statService.readStats(ids);

        for (ForumPost p : posts) {
            ForumPostVO vo = new ForumPostVO();
            vo.setId(p.getId());
            vo.setUserId(p.getUserId());
            vo.setAuthorName(nameMap.getOrDefault(p.getUserId(), "已注销用户"));
            vo.setTitle(p.getTitle());
            if (withDetail) {
                vo.setContent(p.getContent());
            } else {
                vo.setSummary(summary(p.getContent()));
            }
            vo.setCategory(p.getCategory());
            vo.setCourseCode(p.getCourseCode());
            vo.setPostType(p.getPostType());
            vo.setQuotePostId(p.getQuotePostId());
            if (p.getQuotePostId() != null) {
                vo.setQuoteTitle(quoteTitles.get(p.getQuotePostId()));
            }

            ForumStatBo stat = stats.get(p.getId());
            if (stat == null) {
                stat = ForumStatBo.zero();
            }
            vo.setLikeCount(stat.getLikeCount());
            vo.setCommentCount(stat.getCommentCount());
            vo.setFavoriteCount(stat.getFavoriteCount());
            vo.setViewCount(stat.getViewCount());

            vo.setLiked(liked.contains(p.getId()));
            vo.setFavorited(favorited.contains(p.getId()));
            vo.setMine(userId != null && userId.equals(p.getUserId()));

            List<ForumAttachment> list = attMap.get(p.getId());
            vo.setAttachmentCount(list == null ? 0 : list.size());
            if (withDetail && list != null) {
                List<ForumAttachmentVO> avs = new ArrayList<>(list.size());
                for (ForumAttachment a : list) {
                    ForumAttachmentVO av = new ForumAttachmentVO();
                    av.setAttachmentId(a.getId());
                    av.setItemType(a.getItemType() == null ? ForumAttachment.TYPE_FILE : a.getItemType());
                    av.setFileId(a.getFileId());
                    av.setFileName(a.getFileName());
                    av.setFileSize(a.getFileSize());
                    av.setFileType(a.getFileType());
                    av.setChildFileCount(a.getChildFileCount() == null ? 0 : a.getChildFileCount());
                    av.setChildFolderCount(a.getChildFolderCount() == null ? 0 : a.getChildFolderCount());
                    avs.add(av);
                }
                vo.setAttachments(avs);
            }
            vo.setCreatedAt(p.getCreatedAt());
            vos.add(vo);
        }
        return vos;
    }

    private String summary(String content) {
        if (content == null) {
            return "";
        }
        String s = content.replaceAll("<[^>]+>", " ").replaceAll("\\s+", " ").trim();
        return s.length() <= 120 ? s : s.substring(0, 120) + "…";
    }

    private long defaultLong(Long value) {
        return value == null ? 0L : value;
    }

    private static class SnapshotState {
        private int fileCount;
        private int folderCount;
        private int order;
        private long totalBytes;
    }

    /** 推荐排序中间结构 */
    private static class Ranked {
        private final ForumPost post;
        private final double score;

        private Ranked(ForumPost post, double score) {
            this.post = post;
            this.score = score;
        }
    }
}
