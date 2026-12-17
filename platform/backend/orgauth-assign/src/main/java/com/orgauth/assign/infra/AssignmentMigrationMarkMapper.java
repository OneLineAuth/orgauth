package com.orgauth.assign.infra;

import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

/**
 * 人员迁移幂等标记（V13）。
 *
 * <p>幂等键 = {@code (tenant_id, change_id, assignment_id)}。
 * 标记与任职迁移在<b>同一个事务</b>里：先占标记、再迁移；迁移失败整体回滚，标记也一起消失。
 * 这样重试不会重复迁人，也不会出现"标记已写、人没迁"。</p>
 */
@Mapper
public interface AssignmentMigrationMarkMapper {

    @Select("""
            SELECT count(*) FROM orgauth_assign.assignment_migration_mark
            WHERE tenant_id = #{tenantId}
              AND change_id = #{changeId}
              AND assignment_id = #{assignmentId}
            """)
    int exists(@Param("tenantId") String tenantId,
               @Param("changeId") String changeId,
               @Param("assignmentId") String assignmentId);

    /**
     * 占标记。返回 1 = 本事务拿到处理权；0 = 并发重试已被别人占了。
     * {@code ON CONFLICT DO NOTHING} 让并发方不会抛唯一键异常把整个批次打挂。
     */
    @Insert("""
            INSERT INTO orgauth_assign.assignment_migration_mark
                (tenant_id, change_id, assignment_id, migrated_at)
            VALUES
                (#{tenantId}, #{changeId}, #{assignmentId}, now())
            ON CONFLICT (tenant_id, change_id, assignment_id) DO NOTHING
            """)
    int tryMark(@Param("tenantId") String tenantId,
                @Param("changeId") String changeId,
                @Param("assignmentId") String assignmentId);
}
