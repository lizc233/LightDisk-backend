package com.star.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.star.mapper.FileContentIndexMapper;
import com.star.mapper.StorageFileMapper;
import com.star.model.entity.FileContentIndex;
import com.star.model.entity.StorageFile;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;

@Slf4j
@Service
@RequiredArgsConstructor
public class FileContentIndexService {

    private final FileContentIndexMapper indexMapper;
    private final StorageFileMapper storageFileMapper;
    private final FileTextExtractService extractService;

    public void buildIndex(Long storageId) throws Exception {
        StorageFile storage = storageFileMapper.selectById(storageId);
        if (storage == null) {
            throw new IllegalStateException("物理文件记录不存在: " + storageId);
        }
        if (!extractService.supports(storage)) {
            saveResult(storageId, FileContentIndex.STATUS_UNSUPPORTED, null,
                    "仅支持 TXT、DOC、DOCX 正文索引");
            return;
        }

        updateStatus(storageId, FileContentIndex.STATUS_PROCESSING, null);
        try {
            String content = extractService.extract(storage);
            saveResult(storageId, FileContentIndex.STATUS_SUCCESS, content, null);
            log.info("正文索引完成: storageId={}, chars={}", storageId, content.length());
        } catch (UnsupportedOperationException e) {
            saveResult(storageId, FileContentIndex.STATUS_UNSUPPORTED, null, shorten(e.getMessage()));
        } catch (Exception e) {
            markFailed(storageId, e.getMessage());
            throw e;
        }
    }

    public void markFailed(Long storageId, String message) {
        saveResult(storageId, FileContentIndex.STATUS_FAILED, null, shorten(message));
    }

    private void updateStatus(Long storageId, String status, String error) {
        FileContentIndex row = find(storageId);
        if (row == null) {
            row = new FileContentIndex();
            row.setStorageId(storageId);
            row.setStatus(status);
            row.setContentLength(0);
            row.setErrorMessage(error);
            row.setCreatedAt(LocalDateTime.now());
            row.setUpdatedAt(LocalDateTime.now());
            indexMapper.insert(row);
            return;
        }
        row.setStatus(status);
        row.setErrorMessage(error);
        row.setUpdatedAt(LocalDateTime.now());
        indexMapper.updateById(row);
    }

    private void saveResult(Long storageId, String status, String content, String error) {
        FileContentIndex row = find(storageId);
        if (row == null) {
            row = new FileContentIndex();
            row.setStorageId(storageId);
            row.setCreatedAt(LocalDateTime.now());
        }
        row.setStatus(status);
        row.setContent(content);
        row.setContentLength(content == null ? 0 : content.length());
        row.setErrorMessage(error);
        row.setUpdatedAt(LocalDateTime.now());
        if (row.getId() == null) {
            indexMapper.insert(row);
        } else {
            indexMapper.updateById(row);
        }
    }

    private FileContentIndex find(Long storageId) {
        return indexMapper.selectOne(new LambdaQueryWrapper<FileContentIndex>()
                .eq(FileContentIndex::getStorageId, storageId));
    }

    private String shorten(String value) {
        if (value == null) {
            return "索引处理失败";
        }
        return value.length() <= 500 ? value : value.substring(0, 500);
    }
}
