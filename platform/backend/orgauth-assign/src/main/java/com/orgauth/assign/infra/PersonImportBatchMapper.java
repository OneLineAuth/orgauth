package com.orgauth.assign.infra;

import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.time.Instant;
import java.util.List;
import java.util.Map;

/** 人员导入批次：历史、行明细、回滚状态。 */
@Mapper
public interface PersonImportBatchMapper {

    @Insert("""
            INSERT INTO orgauth_assign.import_batch
                (batch_id, tenant_id, batch_type, status, total_count, valid_count,
                 invalid_count, file_name, operator_id, created_at)
            VALUES
                (#{batchId}, #{tenantId}, 'PERSON', 'COMMITTED', #{total}, #{valid},
                 #{invalid}, #{fileName}, #{operatorId}, #{now})
            """)
    int insertBatch(@Param("batchId") String batchId,
                    @Param("tenantId") String tenantId,
                    @Param("total") int total,
                    @Param("valid") int valid,
                    @Param("invalid") int invalid,
                    @Param("fileName") String fileName,
                    @Param("operatorId") String operatorId,
                    @Param("now") Instant now);

    @Insert("""
            INSERT INTO orgauth_assign.import_batch_row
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
            FROM orgauth_assign.import_batch
            WHERE tenant_id = #{tenantId}
            ORDER BY created_at DESC
            LIMIT #{limit}
            """)
    List<Map<String, Object>> listBatches(@Param("tenantId") String tenantId,
                                          @Param("limit") int limit);

    @Select("""
            SELECT batch_id, batch_type, status, total_count, valid_count, invalid_count,
                   file_name, operator_id, created_at, rolled_back_at
            FROM orgauth_assign.import_batch
            WHERE tenant_id = #{tenantId} AND batch_id = #{batchId}
            """)
    Map<String, Object> findBatch(@Param("tenantId") String tenantId,
                                  @Param("batchId") String batchId);

    @Select("""
            SELECT row_no, business_key, entity_id, status, message
            FROM orgauth_assign.import_batch_row
            WHERE tenant_id = #{tenantId} AND batch_id = #{batchId}
            ORDER BY row_no
            """)
    List<Map<String, Object>> listRows(@Param("tenantId") String tenantId,
                                       @Param("batchId") String batchId);

    @Update("""
            UPDATE orgauth_assign.import_batch
            SET status = 'ROLLED_BACK', rolled_back_at = #{now}
            WHERE tenant_id = #{tenantId} AND batch_id = #{batchId} AND status = 'COMMITTED'
            """)
    int markRolledBack(@Param("tenantId") String tenantId,
                       @Param("batchId") String batchId,
                       @Param("now") Instant now);
}
