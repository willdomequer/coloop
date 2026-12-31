package com.coloop.session.mapper;

import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

/** Schema bookkeeping; DDL itself lives in {@code db/schema-v*.sql}. */
@Mapper
public interface SchemaMapper {
    void createVersionTable();

    int currentVersion();

    int recordVersion(@Param("version") int version, @Param("ts") String ts);
}
