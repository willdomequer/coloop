package com.coloop.session.mapper;

import java.util.List;

import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

import com.coloop.session.model.SessionEntity;

@Mapper
public interface SessionMapper {
    int insertIgnore(SessionEntity session);

    int fillTitle(@Param("id") String id, @Param("title") String title);

    SessionEntity findById(@Param("id") String id);

    List<SessionEntity> findByPrefix(@Param("prefix") String prefix, @Param("limit") int limit);

    List<SessionEntity> listRecent(@Param("workspace") String workspace, @Param("limit") int limit);

    int touch(@Param("id") String id, @Param("ts") String ts);

    int updateModelOverride(@Param("id") String id, @Param("model") String model);

    int delete(@Param("id") String id);
}
