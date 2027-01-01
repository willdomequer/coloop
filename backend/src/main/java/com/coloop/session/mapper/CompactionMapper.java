package com.coloop.session.mapper;

import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

import com.coloop.session.model.CompactionEntity;

@Mapper
public interface CompactionMapper {
    int insert(CompactionEntity compaction);

    CompactionEntity latest(@Param("sessionId") String sessionId);

    int countOf(@Param("sessionId") String sessionId);
}
