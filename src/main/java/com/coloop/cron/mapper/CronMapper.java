package com.coloop.cron.mapper;

import java.util.List;

import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

import com.coloop.cron.model.CronJob;
import com.coloop.cron.model.CronRun;

@Mapper
public interface CronMapper {
    int insertJob(CronJob job);

    List<CronJob> findJobs(@Param("id") String id);

    List<CronJob> listJobs();

    List<CronJob> dueJobs(@Param("now") String now);

    int deleteJob(@Param("id") String id);

    int updateEnabled(@Param("id") String id, @Param("enabled") boolean enabled, @Param("nextRunAt") String nextRunAt);

    int markStarted(@Param("id") String id, @Param("nextRunAt") String nextRunAt, @Param("ts") String ts);

    int markManualStarted(@Param("id") String id, @Param("ts") String ts);

    int updateLastStatus(@Param("id") String id, @Param("status") String status);

    int insertRun(CronRun run);

    int finishRun(CronRun run);

    List<CronRun> runs(@Param("jobId") String jobId, @Param("limit") int limit);
}
