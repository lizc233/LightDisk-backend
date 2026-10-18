package com.star.mq;

import com.star.mapper.ConsumedMessageMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;

/**
 * 去重表归档清理
 *
 * <p>consumed_message 只用于拦截"短时间内 Broker 的重复投递"，不需要永久保存。
 * 保留 7 天远超消息的最长存活时间；清理后即便有极旧的消息重投，也只会被当成
 * 新消息再执行一次（业务本身有状态检查兜底），可接受。</p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class ConsumedMessageCleaner {

    private final ConsumedMessageMapper consumedMessageMapper;

    /** 每天凌晨 3:30 清理 7 天前的记录 */
    @Scheduled(cron = "0 30 3 * * ?")
    public void clean() {
        try {
            int removed = consumedMessageMapper.deleteBefore(LocalDateTime.now().minusDays(7));
            if (removed > 0) {
                log.info("【MQ】清理过期去重记录 {} 条", removed);
            }
        } catch (Exception e) {
            // 表还没建时会走到这里，静默即可，不影响主流程
            log.debug("【MQ】清理去重记录失败: {}", e.getMessage());
        }
    }
}
