package com.star.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.star.model.entity.FileContentIndex;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.util.List;

public interface FileContentIndexMapper extends BaseMapper<FileContentIndex> {

    @Insert("INSERT INTO file_content_index(storage_id, status, content_length, created_at, updated_at) "
            + "VALUES(#{storageId}, 'PENDING', 0, NOW(), NOW()) "
            + "ON DUPLICATE KEY UPDATE status = IF(status = 'SUCCESS', status, 'PENDING'), "
            + "error_message = IF(status = 'SUCCESS', error_message, NULL), updated_at = NOW()")
    int upsertPending(@Param("storageId") Long storageId);

    @Select("SELECT DISTINCT fci.storage_id FROM file_content_index fci "
            + "INNER JOIN file f ON f.storage_id = fci.storage_id "
            + "WHERE f.user_id = #{userId} AND f.status = 1 AND fci.status = 'SUCCESS' "
            + "AND fci.content LIKE CONCAT('%', #{escapedKeyword}, '%') ESCAPE '!'")
    List<Long> findMatchedStorageIds(@Param("userId") Long userId,
                                     @Param("escapedKeyword") String escapedKeyword);

    @Select({"<script>",
            "SELECT * FROM file_content_index WHERE storage_id IN ",
            "<foreach collection='storageIds' item='id' open='(' separator=',' close=')'>#{id}</foreach>",
            "</script>"})
    List<FileContentIndex> selectByStorageIds(@Param("storageIds") List<Long> storageIds);
}
