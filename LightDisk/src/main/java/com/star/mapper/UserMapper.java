package com.star.mapper;

import com.star.model.entity.User;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

/**
* @author Lizc233
* @description 针对表【user(用户表)】的数据库操作Mapper
* @createDate 2026-03-27 19:21:43
* @Entity com.star.model.entity.User
*/
public interface UserMapper extends BaseMapper<User> {

    /** 收藏资料包时串行校验并更新逻辑容量，防止并发越过配额。 */
    @Select("SELECT * FROM `user` WHERE id = #{userId} FOR UPDATE")
    User selectByIdForUpdate(@Param("userId") Long userId);
}




