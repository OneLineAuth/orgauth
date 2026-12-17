package com.orgauth.org.infra;

import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.time.Instant;
import java.util.List;
import java.util.Map;

/**
 * 变更执行日志（V14）：只追加。
 *
 * <p>detail 用 JSONB 存，写入时显式 CAST；读取时转 text 交给 app 层解析，
 * 避免 MyBatis 把 JSONB 映射成 PGobject 后序列化不确定。</p>
 */
@Mapper
public interface ChangeExecutionLogMapper {

    @Insert("""
            INSERT INTO orgauth_org.org_change_execution_log
                (log_id, tenant_id, change_id, step, level, message, detail, actor_id, created_at)
            VALUES
                (#{logId}, #{tenantId}, #{changeId}, #{step}, #{level}, #{message},
                 CAST(#{detail} AS jsonb), #{actorId}, #{now})
            """)
    int insert(@Param("logId") String logId,
               @Param("tenantId") String tenantId,
               @Param("changeId") String changeId,
               @Param("step") String step,
               @Param("level") String level,
               @Param("message") String message,
               @Param("detail") String detailJson,
               @Param("actorId") String actorId,
               @Param("now") Instant now);

    @Select("""
            SELECT log_id      AS "logId",
                   step        AS "step",
                   level       AS "level",
                   message     AS "message",
                   detail::text AS "detail",
                   actor_id    AS "actorId",
                   created_at  AS "createdAt"
            FROM orgauth_org.org_change_execution_log
            WHERE tenant_id = #{tenantId} AND change_id = #{changeId}
              AND created_at >= now() - make_interval(days => #{retentionDays})
            ORDER BY created_at, log_id
            LIMIT 200
            """)
    List<Map<String, Object>> selectByChange(@Param("tenantId") String tenantId,
                                             @Param("changeId") String changeId,
                                             @Param("retentionDays") int retentionDays);
}
