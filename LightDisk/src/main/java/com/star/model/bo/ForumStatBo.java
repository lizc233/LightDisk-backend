package com.star.model.bo;

import lombok.Data;

/**
 * 帖子互动计数（读路径用）：Redis 命中则取缓存值，未命中回源数据库
 */
@Data
public class ForumStatBo {

    private long likeCount;
    private long commentCount;
    private long favoriteCount;
    private long viewCount;

    public static ForumStatBo zero() {
        return new ForumStatBo();
    }

    /** 热度原始分：收藏=真实需求（转存），权重最高；点赞可能是人情，权重次之 */
    public double rawScore() {
        return favoriteCount * 5.0 + likeCount * 3.0 + commentCount * 2.0 + viewCount;
    }
}
