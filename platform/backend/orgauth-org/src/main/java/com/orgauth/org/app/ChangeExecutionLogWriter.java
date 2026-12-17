package com.orgauth.org.app;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.orgauth.common.id.IdGenerator;
import com.orgauth.common.temporal.ActorContext;
import com.orgauth.common.time.ClockProvider;
import com.orgauth.org.infra.ChangeExecutionLogMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.util.Map;

/**
 * 变更执行日志写入器。
 *
 * <p><b>正常步骤</b>：在业务事务内写，随业务一起提交/回滚（成功步骤只应存在于成功的执行里）。
 * <b>失败步骤</b>：用 {@link Propagation#REQUIRES_NEW} 独立事务写 —— 业务事务回滚后，
 * "为什么失败"仍要留在库里。</p>
 *
 * <p>失败日志本身写不进去时：只打 error，不抛、不替换原始异常。日志失败不能掩盖业务失败。</p>
 */
@Component
public class ChangeExecutionLogWriter {

    private static final Logger log = LoggerFactory.getLogger(ChangeExecutionLogWriter.class);
    private static final int MAX_MESSAGE = 500;

    private final ChangeExecutionLogMapper mapper;
    private final IdGenerator idGenerator;
    private final ObjectMapper objectMapper;
    private final ClockProvider clock;

    public ChangeExecutionLogWriter(ChangeExecutionLogMapper mapper, IdGenerator idGenerator,
                                    ObjectMapper objectMapper, ClockProvider clock) {
        this.mapper = mapper;
        this.idGenerator = idGenerator;
        this.objectMapper = objectMapper;
        this.clock = clock;
    }

    /** 正常步骤：加入当前业务事务。 */
    public void info(String tenantId, String changeId, String step, String message,
                     Map<String, Object> detail) {
        write(tenantId, changeId, step, "INFO", message, detail, ActorContext.current());
    }

    public void warn(String tenantId, String changeId, String step, String message,
                     Map<String, Object> detail) {
        write(tenantId, changeId, step, "WARN", message, detail, ActorContext.current());
    }

    /**
     * 失败步骤：独立事务。调用方在 catch 中调用后必须继续 rethrow 原始异常。
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void failed(String tenantId, String changeId, RuntimeException error) {
        try {
            String detail = "{\"exception\":\"" + safe(error.getClass().getSimpleName())
                    + "\",\"message\":\"" + safe(error.getMessage()) + "\"}";
            // 这里直接走 mapper，避免再走一次同类的 info（REQUIRES_NEW 内自调用不触发代理也不影响）
            mapper.insert(idGenerator.nextId(), tenantId, changeId, "FAILED", "ERROR",
                    truncate("执行失败：" + safe(error.getMessage())), detail,
                    ActorContext.current(), clock.now());
        } catch (Exception logError) {
            // 日志写不进去不能掩盖原始失败
            log.error("写变更失败日志失败 change_id={}：{}（原始异常：{}）",
                    changeId, logError.toString(), error.toString());
        }
    }

    private void write(String tenantId, String changeId, String step, String level,
                       String message, Map<String, Object> detail, String actorId) {
        String detailJson = null;
        if (detail != null && !detail.isEmpty()) {
            try {
                detailJson = objectMapper.writeValueAsString(detail);
            } catch (Exception e) {
                // detail 序列化失败不应阻断业务；降级为只写 message，并留 WARN
                log.warn("变更日志 detail 序列化失败，降级为不带 detail：step={} change_id={}", step, changeId);
            }
        }
        mapper.insert(idGenerator.nextId(), tenantId, changeId, step, level,
                truncate(message), detailJson, actorId, clock.now());
    }

    private static String truncate(String value) {
        if (value == null) {
            return null;
        }
        return value.length() <= MAX_MESSAGE ? value : value.substring(0, MAX_MESSAGE);
    }

    /** JSON 字符串转义：只处理双引号/反斜杠/换行，异常消息不需要完整 JSON 语义。 */
    private static String safe(String value) {
        if (value == null) {
            return "";
        }
        return value.replace("\\", "\\\\").replace("\"", "\\\"")
                .replace("\n", " ").replace("\r", " ");
    }
}
