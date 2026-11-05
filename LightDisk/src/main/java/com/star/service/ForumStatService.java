package com.star.service;

import com.star.model.bo.ForumStatBo;

import java.util.Collection;
import java.util.List;
import java.util.Map;

/**
 * 帖子计数与热榜缓存。
 *
 * <p>设计取舍：计数是「展示型数据」——写多读也多，且允许短暂偏差，
 * 因此把 Redis 当唯一写入口（HINCRBY 原子），MySQL 只做异步落库。</p>
 *
 * <p>回写用「绝对量覆盖」而不是「增量累加」：
 * 增量回写在重放时会重复累加，绝对量覆盖重放多少次结果都一样，天然幂等。</p>
 */
public interface ForumStatService {

    void incrLike(Long postId, long delta);

    void incrComment(Long postId, long delta);

    void incrFavorite(Long postId, long delta);

    void incrView(Long postId, long delta);

    /** 单帖计数 */
    ForumStatBo readStat(Long postId);

    /** 批量计数（feed 用），未命中的一次性回源 */
    Map<Long, ForumStatBo> readStats(Collection<Long> postIds);

    /** 热榜帖子ID（按热度分倒序），Redis 不可用时返回空列表由调用方回源 */
    List<Long> hotPostIds(int limit);
}
