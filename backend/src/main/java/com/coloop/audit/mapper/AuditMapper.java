package com.coloop.audit.mapper;

import java.util.List;

import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

import com.coloop.audit.model.AuditEntry;

@Mapper
public interface AuditMapper {
    int insert(AuditEntry entry);

    List<AuditEntry> latest(@Param("limit") int limit);
}
