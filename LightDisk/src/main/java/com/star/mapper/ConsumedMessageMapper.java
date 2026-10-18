package com.star.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.star.model.entity.ConsumedMessage;
import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Param;

import java.time.LocalDateTime;

/**
 * 消息幂等去重表 Mapper
 *
 * <p>判重靠主键唯一约束，用 INSERT IGNORE 把「并发竞态」交给数据库处理：
 * 返回 1 表示这次抢到了（首次消费），返回 0 表示别人已经消费过。</p>
 */
public interface ConsumedMessageMapper extends BaseMapper<ConsumedMessage> {

    /**
     * 原子判重写入。
     *
     * @return 1 = 首次消费（调用方继续执行业务）；0 = 已消费过（调用方直接 ack 返回）
     */
    @Insert("INSERT IGNORE INTO consumed_message (message_id, queue_name, consumed_at) "
            + "VALUES (#{messageId}, #{queueName}, #{consumedAt})")
    int insertIgnore(@Param("messageId") String messageId,
                     @Param("queueName") String queueName,
                     @Param("consumedAt") LocalDateTime consumedAt);

    /** 业务失败时撤销判重标记，允许消息重投后真正再跑一次 */
    @Delete("DELETE FROM consumed_message WHERE message_id = #{messageId}")
    int deleteByMessageId(@Param("messageId") String messageId);

    /** 归档清理：删掉指定时间之前的记录，避免表无限膨胀 */
    @Delete("DELETE FROM consumed_message WHERE consumed_at < #{before}")
    int deleteBefore(@Param("before") LocalDateTime before);
}
