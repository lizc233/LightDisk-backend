package com.star.monitor;

import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

/**
 * MQ 可靠性埋点
 *
 * <p>只做计数与告警日志，不引入外部监控依赖。统计的是「每个周期内的增量」，
 * 打印后清零，所以日志里看到的都是本周期新增的异常数。</p>
 *
 * <p>覆盖四类"消息蒸发"场景：
 * <ol>
 *   <li>confirmFail：生产者以为发了，Broker 其实没收到（未落盘）</li>
 *   <li>returnFail：到了 Broker 但路由不到队列，被静默丢弃</li>
 *   <li>duplicate：重复投递命中去重表（说明 Broker 重投过）</li>
 *   <li>deadLetter：重试到上限后转投 DLQ（需要人工排查）</li>
 * </ol>
 */
@Slf4j
@Component
public class MqReliabilityMetrics {

    private final AtomicLong confirmOk = new AtomicLong();
    private final AtomicLong confirmFail = new AtomicLong();
    private final AtomicLong returnFail = new AtomicLong();
    private final AtomicLong duplicate = new AtomicLong();
    private final AtomicLong deadLetter = new AtomicLong();
    private final AtomicLong retried = new AtomicLong();

    public void incrConfirmOk() {
        confirmOk.incrementAndGet();
    }

    public void incrConfirmFail() {
        confirmFail.incrementAndGet();
    }

    public void incrReturnFail() {
        returnFail.incrementAndGet();
    }

    public void incrDuplicate() {
        duplicate.incrementAndGet();
    }

    public void incrDeadLetter() {
        deadLetter.incrementAndGet();
    }

    public void incrRetried() {
        retried.incrementAndGet();
    }

    /** 当前累计值快照（不清零），便于日后接入 /actuator 或管理后台 */
    public Map<String, Long> snapshot() {
        Map<String, Long> data = new LinkedHashMap<String, Long>();
        data.put("confirmOk", confirmOk.get());
        data.put("confirmFail", confirmFail.get());
        data.put("returnFail", returnFail.get());
        data.put("duplicate", duplicate.get());
        data.put("deadLetter", deadLetter.get());
        data.put("retried", retried.get());
        return data;
    }

    /**
     * 每 5 分钟输出一次「本周期增量」，只在有异常时打日志，正常情况零噪音。
     * 用 WARN 级别，便于在日志告警规则里直接匹配。
     */
    @Scheduled(initialDelay = 300_000L, fixedDelay = 300_000L)
    public void report() {
        long fail = confirmFail.getAndSet(0);
        long ret = returnFail.getAndSet(0);
        long dup = duplicate.getAndSet(0);
        long dead = deadLetter.getAndSet(0);
        long retry = retried.getAndSet(0);
        long ok = confirmOk.getAndSet(0);

        if (fail > 0 || ret > 0 || dup > 0 || dead > 0) {
            log.warn("【MQ可靠性】近5分钟: confirm成功={}, confirm失败={}, 路由失败={}, 重复投递={}, 转死信={}, 重试={}",
                    ok, fail, ret, dup, dead, retry);
        }
        if (dead > 0) {
            log.error("【MQ可靠性】有 {} 条消息进入死信队列 lightdisk.dlq，需人工排查并重投", dead);
        }
    }
}
