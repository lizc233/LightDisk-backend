package com.star.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.star.config.RabbitMQConfig;
import com.star.mapper.FileContentIndexMapper;
import com.star.mapper.FileMapper;
import com.star.mapper.StorageFileMapper;
import com.star.model.entity.File;
import com.star.model.entity.FileContentIndex;
import com.star.model.entity.StorageFile;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.amqp.rabbit.connection.CorrelationData;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

@Slf4j
@Service
@RequiredArgsConstructor
public class FileContentIndexPublisher {

    private final RabbitTemplate rabbitTemplate;
    private final FileContentIndexMapper indexMapper;
    private final FileMapper fileMapper;
    private final StorageFileMapper storageFileMapper;
    private final FileTextExtractService extractService;

    /**
     * 先记录待处理状态，再在当前事务提交后投递，避免消费者先于上传事务读到数据。
     */
    public boolean schedule(Long storageId) {
        if (storageId == null) {
            return false;
        }
        StorageFile storage = storageFileMapper.selectById(storageId);
        if (storage == null || !extractService.supports(storage)) {
            return false;
        }
        FileContentIndex existing = indexMapper.selectOne(new LambdaQueryWrapper<FileContentIndex>()
                .eq(FileContentIndex::getStorageId, storageId));
        if (existing != null && (FileContentIndex.STATUS_SUCCESS.equals(existing.getStatus())
                || FileContentIndex.STATUS_UNSUPPORTED.equals(existing.getStatus()))) {
            return false;
        }
        indexMapper.upsertPending(storageId);

        Runnable publish = () -> publish(storageId);
        if (TransactionSynchronizationManager.isSynchronizationActive()
                && TransactionSynchronizationManager.isActualTransactionActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    publish.run();
                }
            });
        } else {
            publish.run();
        }
        return true;
    }

    /** 对当前用户已有的可索引文件补建；storage_id 去重后投递。 */
    public int scheduleUserFiles(Long userId) {
        List<File> files = fileMapper.selectList(new LambdaQueryWrapper<File>()
                .eq(File::getUserId, userId)
                .eq(File::getStatus, 1));
        Set<Long> storageIds = new HashSet<>();
        for (File file : files) {
            if (file.getStorageId() != null) {
                storageIds.add(file.getStorageId());
            }
        }
        int scheduled = 0;
        for (Long storageId : storageIds) {
            if (schedule(storageId)) {
                scheduled++;
            }
        }
        return scheduled;
    }

    private void publish(Long storageId) {
        String messageId = "file-index-" + storageId + "-" + UUID.randomUUID();
        Map<String, Object> payload = new HashMap<>();
        payload.put("storageId", storageId);
        try {
            rabbitTemplate.convertAndSend(RabbitMQConfig.EXCHANGE_NAME,
                    RabbitMQConfig.ROUTING_FILE_UPLOADED, payload,
                    message -> {
                        message.getMessageProperties().setMessageId(messageId);
                        message.getMessageProperties().setDeliveryMode(
                                org.springframework.amqp.core.MessageDeliveryMode.PERSISTENT);
                        return message;
                    }, new CorrelationData(messageId));
        } catch (Exception e) {
            // PENDING 记录保留，用户可通过补建接口再次投递。
            log.warn("正文索引消息投递失败，保留待补建状态: storageId={}, err={}",
                    storageId, e.getMessage());
        }
    }
}
