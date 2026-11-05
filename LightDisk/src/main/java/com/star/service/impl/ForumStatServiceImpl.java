package com.star.service.impl;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper;
import com.star.mapper.ForumPostMapper;
import com.star.model.bo.ForumStatBo;
import com.star.model.entity.ForumPost;
import com.star.service.ForumStatService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ZSetOperations;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;

/**
 * 计数与热榜实现。
 *
 * <pre>
 * 写路径：HINCRBY ld:forum:cnt:{postId} + SADD ld:forum:dirty {postId} + ZINCRBY 热榜
 * 落库  ：定时 SMEMBERS dirty → 读整个 Hash → UPDATE 绝对量 → SREM
 * 读路径：HGETALL 命中直接返回；未命中 selectBatchIds 回源并回填
 * </pre>
 *
 * <p>Redis 整体不可用时：写直接落数据库（原子自增 SQL），读直接查库，
 * 功能降级但可用——计数不是强一致数据，不应成为单点。</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ForumStatServiceImpl implements ForumStatService {

    private static final String KEY_CNT = "ld:forum:cnt:";
    private static final String KEY_DIRTY = "ld:forum:dirty";
    private static final String KEY_HOT = "ld:forum:hot";

    private static final String F_LIKE = "like";
    private static final String F_COMMENT = "comment";
    private static final String F_FAVORITE = "favorite";
    private static final String F_VIEW = "view";

    /** 计数缓存 TTL：仅做长时间无访问的自然淘汰，热点帖由回写不断续期 */
    private static final long CNT_TTL_SECONDS = 3600L;
    /** 单轮回写上限，避免定时任务占用过久 */
    private static final int FLUSH_BATCH = 200;
    /** 热榜只覆盖最近 30 天，且最多 2000 条 */
    private static final int HOT_WINDOW_DAYS = 30;
    private static final int HOT_SCAN_LIMIT = 2000;

    private final StringRedisTemplate redis;
    private final ForumPostMapper postMapper;

    // ==================== 写：计数 + 脏标记 ====================

    @Override
    public void incrLike(Long postId, long delta) {
        incr(postId, F_LIKE, delta);
    }

    @Override
    public void incrComment(Long postId, long delta) {
        incr(postId, F_COMMENT, delta);
    }

    @Override
    public void incrFavorite(Long postId, long delta) {
        incr(postId, F_FAVORITE, delta);
    }

    @Override
    public void incrView(Long postId, long delta) {
        incr(postId, F_VIEW, delta);
    }

    private void incr(Long postId, String field, long delta) {
        if (postId == null || delta == 0) {
            return;
        }
        String key = KEY_CNT + postId;
        try {
            redis.opsForHash().increment(key, field, delta);
            redis.expire(key, CNT_TTL_SECONDS, TimeUnit.SECONDS);
            redis.opsForSet().add(KEY_DIRTY, String.valueOf(postId));
            // 热榜先按权重增量累加，定时任务再用时间衰减全量重建
            redis.opsForZSet().incrementScore(KEY_HOT, String.valueOf(postId), weight(field) * delta);
        } catch (Exception e) {
            // Redis 不可用：退化为数据库原子自增，宁可慢也不能丢计数
            log.warn("[社区] Redis 计数失败，降级直写数据库 postId={} field={}: {}", postId, field, e.getMessage());
            String column = column(field);
            try {
                postMapper.update(null, new UpdateWrapper<ForumPost>()
                        .eq("id", postId)
                        .setSql(column + " = " + column + " + (" + delta + ")"));
            } catch (Exception ex) {
                log.error("[社区] 计数降级写库同样失败 postId={} field={}", postId, field, ex);
            }
        }
    }

    // ==================== 读：缓存优先，未命中回源 ====================

    @Override
    public ForumStatBo readStat(Long postId) {
        if (postId == null) {
            return ForumStatBo.zero();
        }
        Map<Long, ForumStatBo> one = readStats(java.util.Collections.singletonList(postId));
        ForumStatBo bo = one.get(postId);
        return bo == null ? ForumStatBo.zero() : bo;
    }

    @Override
    public Map<Long, ForumStatBo> readStats(Collection<Long> postIds) {
        Map<Long, ForumStatBo> result = new HashMap<>();
        if (postIds == null || postIds.isEmpty()) {
            return result;
        }
        List<Long> miss = new ArrayList<>();
        boolean redisOk = true;
        try {
            for (Long id : postIds) {
                if (id == null) {
                    continue;
                }
                Map<Object, Object> cached = redis.opsForHash().entries(KEY_CNT + id);
                if (cached == null || cached.isEmpty()) {
                    miss.add(id);
                } else {
                    result.put(id, fromMap(cached));
                }
            }
        } catch (Exception e) {
            redisOk = false;
            log.warn("[社区] Redis 计数不可用，全部回源数据库: {}", e.getMessage());
            result.clear();
            miss = new ArrayList<>(postIds);
        }

        if (!miss.isEmpty()) {
            Map<Long, ForumPost> posts = new HashMap<>();
            try {
                List<ForumPost> rows = postMapper.selectBatchIds(miss);
                for (ForumPost p : rows) {
                    posts.put(p.getId(), p);
                }
            } catch (Exception e) {
                log.warn("[社区] 回源查询帖子失败: {}", e.getMessage());
            }
            for (Long id : miss) {
                if (id == null) {
                    continue;
                }
                ForumPost p = posts.get(id);
                ForumStatBo bo = p == null ? ForumStatBo.zero() : fromPost(p);
                result.put(id, bo);
                if (p != null && redisOk) {
                    cacheStat(id, bo);
                }
            }
        }
        return result;
    }

    @Override
    public List<Long> hotPostIds(int limit) {
        List<Long> ids = new ArrayList<>();
        if (limit <= 0) {
            return ids;
        }
        try {
            Set<String> raw = redis.opsForZSet().reverseRange(KEY_HOT, 0, limit - 1);
            if (raw == null) {
                return ids;
            }
            for (String s : raw) {
                try {
                    ids.add(Long.valueOf(s));
                } catch (NumberFormatException ignore) {
                    // 脏 member 直接跳过
                }
            }
        } catch (Exception e) {
            log.warn("[社区] 热榜读取失败，将由调用方回源: {}", e.getMessage());
        }
        return ids;
    }

    // ==================== 定时：绝对量回写 + 热榜重建 ====================

    /**
     * 把脏帖子的计数按「绝对量」刷回数据库。
     *
     * <p>写回后二次比对：如果回写期间该帖计数又被改动，重新标脏，
     * 避免把新产生的变更漏掉（这是 SREM 与 HINCRBY 并发时的经典窗口）。</p>
     */
    @Scheduled(fixedDelayString = "${lightdisk.forum.flush-interval:3000}")
    public void flushDirtyStats() {
        Set<String> dirty;
        try {
            dirty = redis.opsForSet().members(KEY_DIRTY);
        } catch (Exception e) {
            return;
        }
        if (dirty == null || dirty.isEmpty()) {
            return;
        }
        int handled = 0;
        for (String raw : dirty) {
            if (handled++ >= FLUSH_BATCH) {
                break;
            }
            Long postId;
            try {
                postId = Long.valueOf(raw);
            } catch (NumberFormatException e) {
                redis.opsForSet().remove(KEY_DIRTY, raw);
                continue;
            }
            String cntKey = KEY_CNT + postId;
            try {
                Map<Object, Object> snapshot = redis.opsForHash().entries(cntKey);
                if (snapshot == null || snapshot.isEmpty()) {
                    redis.opsForSet().remove(KEY_DIRTY, raw);
                    continue;
                }
                postMapper.update(null, new UpdateWrapper<ForumPost>()
                        .eq("id", postId)
                        .set("like_count", getLong(snapshot, F_LIKE))
                        .set("comment_count", getLong(snapshot, F_COMMENT))
                        .set("favorite_count", getLong(snapshot, F_FAVORITE))
                        .set("view_count", getLong(snapshot, F_VIEW)));
                redis.opsForSet().remove(KEY_DIRTY, raw);
                Map<Object, Object> after = redis.opsForHash().entries(cntKey);
                if (after != null && !after.equals(snapshot)) {
                    redis.opsForSet().add(KEY_DIRTY, raw);
                }
            } catch (Exception e) {
                log.warn("[社区] 计数回写失败 postId={}: {}", postId, e.getMessage());
            }
        }
    }

    /**
     * 定时全量重建热榜：DB 计数（Redis 优先）→ 时间衰减打分 → 覆盖 ZSET。
     */
    @Scheduled(fixedDelayString = "${lightdisk.forum.hot-interval:300000}",
            initialDelayString = "${lightdisk.forum.hot-initial-delay:60000}")
    public void rebuildHotRank() {
        try {
            LocalDateTime since = LocalDateTime.now().minusDays(HOT_WINDOW_DAYS);
            List<ForumPost> posts = postMapper.selectList(new LambdaQueryWrapper<ForumPost>()
                    .eq(ForumPost::getStatus, 1)
                    .ge(ForumPost::getCreatedAt, since)
                    .orderByDesc(ForumPost::getCreatedAt)
                    .last("limit " + HOT_SCAN_LIMIT));
            if (posts.isEmpty()) {
                return;
            }
            List<Long> ids = new ArrayList<>(posts.size());
            for (ForumPost p : posts) {
                ids.add(p.getId());
            }
            Map<Long, ForumStatBo> stats = readStats(ids);

            LocalDateTime now = LocalDateTime.now();
            Set<ZSetOperations.TypedTuple<String>> tuples = new HashSet<>();
            for (ForumPost p : posts) {
                ForumStatBo stat = stats.get(p.getId());
                if (stat == null) {
                    stat = ForumStatBo.zero();
                }
                double hours = p.getCreatedAt() == null
                        ? 0d
                        : Math.max(0d, Duration.between(p.getCreatedAt(), now).toMinutes() / 60.0);
                // 分子 +1 让刚发布的帖子不至于直接为 0；分母做 1.5 次方衰减，半衰窗口约数小时
                double score = (stat.rawScore() + 1.0) / Math.pow(hours + 2.0, 1.5);
                tuples.add(ZSetOperations.TypedTuple.of(String.valueOf(p.getId()), score));
            }
            if (!tuples.isEmpty()) {
                redis.delete(KEY_HOT);
                redis.opsForZSet().add(KEY_HOT, tuples);
            }
        } catch (Exception e) {
            log.warn("[社区] 热榜重建失败: {}", e.getMessage());
        }
    }

    // ==================== 内部工具 ====================

    private void cacheStat(Long postId, ForumStatBo bo) {
        try {
            Map<String, String> map = new HashMap<>(8);
            map.put(F_LIKE, String.valueOf(bo.getLikeCount()));
            map.put(F_COMMENT, String.valueOf(bo.getCommentCount()));
            map.put(F_FAVORITE, String.valueOf(bo.getFavoriteCount()));
            map.put(F_VIEW, String.valueOf(bo.getViewCount()));
            String key = KEY_CNT + postId;
            redis.opsForHash().putAll(key, map);
            redis.expire(key, CNT_TTL_SECONDS, TimeUnit.SECONDS);
        } catch (Exception e) {
            log.debug("[社区] 计数回填失败 postId={}: {}", postId, e.getMessage());
        }
    }

    private ForumStatBo fromMap(Map<Object, Object> m) {
        ForumStatBo bo = new ForumStatBo();
        bo.setLikeCount(getLong(m, F_LIKE));
        bo.setCommentCount(getLong(m, F_COMMENT));
        bo.setFavoriteCount(getLong(m, F_FAVORITE));
        bo.setViewCount(getLong(m, F_VIEW));
        return bo;
    }

    private ForumStatBo fromPost(ForumPost p) {
        ForumStatBo bo = new ForumStatBo();
        bo.setLikeCount(nz(p.getLikeCount()));
        bo.setCommentCount(nz(p.getCommentCount()));
        bo.setFavoriteCount(nz(p.getFavoriteCount()));
        bo.setViewCount(nz(p.getViewCount()));
        return bo;
    }

    private long getLong(Map<Object, Object> m, String field) {
        Object v = m.get(field);
        if (v == null) {
            return 0L;
        }
        try {
            return Long.parseLong(v.toString());
        } catch (NumberFormatException e) {
            return 0L;
        }
    }

    private long nz(Integer v) {
        return v == null ? 0L : v.longValue();
    }

    private static double weight(String field) {
        if (F_FAVORITE.equals(field)) {
            return 5.0;
        }
        if (F_LIKE.equals(field)) {
            return 3.0;
        }
        if (F_COMMENT.equals(field)) {
            return 2.0;
        }
        return 1.0;
    }

    private static String column(String field) {
        if (F_LIKE.equals(field)) {
            return "like_count";
        }
        if (F_COMMENT.equals(field)) {
            return "comment_count";
        }
        if (F_FAVORITE.equals(field)) {
            return "favorite_count";
        }
        return "view_count";
    }
}
