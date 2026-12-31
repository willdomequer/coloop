package com.coloop.session.mapper;

import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

import com.coloop.session.model.RunEntity;
import com.coloop.session.model.UsageTotals;

@Mapper
public interface RunMapper {
    int upsertStart(RunEntity run);

    int finish(RunEntity run);

    UsageTotals usageOf(@Param("sessionId") String sessionId);
}
