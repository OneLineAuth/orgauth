package com.orgauth.org.infra;

import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.time.Instant;
import java.util.List;
import java.util.Map;

/** 组织导入批次：历史、行明细、回滚安全检查。 */
@Mapper
public interface OrgImportBatchMapper {

    @Insert("""
            INSERT INTO orgauth_org.import_batch
                (batch_id, tenant_id, batch_type, status, total_count, valid_count,
                 invalid_count, file_name, operator_id, created_at)
            VALUES
                (#{batchId}, #{tenantId}, #{batchType}, 'COMMITTED', #{total}, #{valid},
                 #{invalid}, #{fileName}, #{operatorId}, #{now})
            """)
    int insertBatch(@Param("batchId") String batchId,
                    @Param("tenantId") String tenantId,
                    @Param("batchType") String batchType,
                    @Param("total") int total,
                    @Param("valid") int valid,
                    @Param("invalid") int invalid,
                    @Param("fileName") String fileName,
                    @Param("operatorId") String operatorId,
                    @Param("now") Instant now);

    @Insert("""
            INSERT INTO orgauth_org.import_batch_row
                (row_id, batch_id, tenant_id, row_no, business_key, entity_id, status, message, created_at)
            VALUES
                (#{rowId}, #{batchId}, #{tenantId}, #{rowNo}, #{businessKey}, #{entityId},
                 #{status}, #{message}, #{now})
            """)
    int insertRow(@Param("rowId") String rowId,
                  @Param("batchId") String batchId,
                  @Param("tenantId") String tenantId,
                  @Param("rowNo") int rowNo,
                  @Param("businessKey") String businessKey,
                  @Param("entityId") String entityId,
                  @Param("status") String status,
                  @Param("message") String message,
                  @Param("now") Instant now);

    @Select("""
            SELECT batch_id, batch_type, status, total_count, valid_count, invalid_count,
                   file_name, operator_id, created_at, rolled_back_at
            FROM orgauth_org.import_batch
            WHERE tenant_id = #{tenantId}
            ORDER BY created_at DESC
            LIMIT #{limit}
            """)
    List<Map<String, Object>> listBatches(@Param("tenantId") String tenantId,
                                          @Param("limit") int limit);

    @Select("""
            SELECT batch_id, batch_type, status, total_count, valid_count, invalid_count,
                   file_name, operator_id, created_at, rolled_back_at
            FROM orgauth_org.import_batch
            WHERE tenant_id = #{tenantId} AND batch_id = #{batchId}
            """)
    Map<String, Object> findBatch(@Param("tenantId") String tenantId,
                                  @Param("batchId") String batchId);

    @Select("""
            SELECT row_no, business_key, entity_id, status, message
            FROM orgauth_org.import_batch_row
            WHERE tenant_id = #{tenantId} AND batch_id = #{batchId}
            ORDER BY row_no
            """)
    List<Map<String, Object>> listRows(@Param("tenantId") String tenantId,
                                       @Param("batchId") String batchId);

    @Update("""
            UPDATE orgauth_org.import_batch
            SET status = 'ROLLED_BACK', rolled_back_at = #{now}
            WHERE tenant_id = #{tenantId} AND batch_id = #{batchId} AND status = 'COMMITTED'
            """)
    int markRolledBack(@Param("tenantId") String tenantId,
                       @Param("batchId") String batchId,
                       @Param("now") Instant now);

    /** 批次内组织是否还有批次外的子节点。 */
    @Select("""
            SELECT count(*)
            FROM orgauth_org.org_hierarchy h
            WHERE h.tenant_id = #{tenantId}
              AND h.transaction_to = 'infinity'::timestamptz
              AND h.record_status = 'ACTIVE'
              AND h.parent_id IN
                  (SELECT entity_id FROM orgauth_org.import_batch_row
                    WHERE tenant_id = #{tenantId} AND batch_id = #{batchId}
                      AND entity_id IS NOT NULL)
              AND h.child_id NOT IN
                  (SELECT entity_id FROM orgauth_org.import_batch_row
                    WHERE tenant_id = #{tenantId} AND batch_id = #{batchId}
                      AND entity_id IS NOT NULL)
            """)
    int countChildrenOutsideBatch(@Param("tenantId") String tenantId,
                                  @Param("batchId") String batchId);

    /** 批次内组织是否已被任职/变更引用。 */
    @Select("""
            SELECT count(*)
            FROM orgauth_assign.assignment a
            WHERE a.tenant_id = #{tenantId}
              AND a.transaction_to = 'infinity'::timestamptz
              AND a.record_status = 'ACTIVE'
              AND a.org_unit_id IN
                  (SELECT entity_id FROM orgauth_org.import_batch_row
                    WHERE tenant_id = #{tenantId} AND batch_id = #{batchId}
                      AND entity_id IS NOT NULL)
            """)
    int countAssignmentsForBatch(@Param("tenantId") String tenantId,
                                 @Param("batchId") String batchId);

    @Delete("""
            <script>
            DELETE FROM orgauth_org.org_hierarchy
            WHERE tenant_id = #{tenantId}
              AND child_id IN
              <foreach collection="ids" item="id" open="(" separator="," close=")">#{id}</foreach>
            </script>
            """)
    int deleteHierarchy(@Param("tenantId") String tenantId, @Param("ids") List<String> ids);

    @Delete("""
            <script>
            DELETE FROM orgauth_org.org_unit
            WHERE tenant_id = #{tenantId}
              AND org_unit_id IN
              <foreach collection="ids" item="id" open="(" separator="," close=")">#{id}</foreach>
            </script>
            """)
    int deleteOrgUnits(@Param("tenantId") String tenantId, @Param("ids") List<String> ids);
}
