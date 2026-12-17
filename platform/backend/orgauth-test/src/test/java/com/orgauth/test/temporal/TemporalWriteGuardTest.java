package com.orgauth.test.temporal;

import com.orgauth.common.error.KernelErrorCode;
import com.orgauth.common.exception.BizException;
import com.orgauth.common.temporal.TemporalColumnPolicy;
import com.orgauth.common.temporal.TemporalWriteGuard;
import com.orgauth.common.temporal.WriteActor;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 列不可变守卫测试（对应冻结包 §3.1 的 org_unit 行）。
 *
 * <p>为什么这几条必须存在：守卫本身也可能写错（比较的 key 名对不上、漏了某个 actor 判断），
 * 而守卫写错的后果是"看起来有保护、实际上没保护"，比完全没有更危险。
 */
class TemporalWriteGuardTest {

    private static final String TABLE = "org_unit";

    private final TemporalWriteGuard guard = new TemporalWriteGuard(TemporalColumnPolicy.of(Map.of(
            TABLE, new TemporalColumnPolicy.TableRule(
                    List.of("tenant_id", "org_unit_id", "org_code"),
                    List.of("lifecycle_status", "legal_entity_id", "org_nature")))));

    private Map<String, Object> snapshot(String orgCode, String lifecycle) {
        Map<String, Object> map = new HashMap<>();
        map.put("tenant_id", "T001");
        map.put("org_unit_id", "1001");
        map.put("org_code", orgCode);
        map.put("lifecycle_status", lifecycle);
        map.put("legal_entity_id", "LE01");
        map.put("org_nature", "EMPLOYMENT");
        map.put("org_name", "研发一部");
        return map;
    }

    @Test
    @DisplayName("改 org_code 一律拒绝：改编码等于换实体")
    void immutableColumnRejected() {
        assertThatThrownBy(() -> guard.assertNewVersionAllowed(TABLE, WriteActor.BUSINESS_API,
                snapshot("OU-A", "NORMAL"), snapshot("OU-B", "NORMAL")))
                .isInstanceOfSatisfying(BizException.class,
                        ex -> assertThat(ex.getCode()).isEqualTo(KernelErrorCode.IMMUTABLE_COLUMN.code()));
    }

    @Test
    @DisplayName("业务 actor 改 lifecycle_status 拒绝；系统 Job 允许")
    void systemOnlyColumnActorSensitive() {
        Map<String, Object> before = snapshot("OU-A", "NORMAL");
        Map<String, Object> after = snapshot("OU-A", "DISSOLVED");

        assertThatThrownBy(() -> guard.assertNewVersionAllowed(TABLE, WriteActor.BUSINESS_API, before, after))
                .isInstanceOfSatisfying(BizException.class,
                        ex -> assertThat(ex.getCode()).isEqualTo(KernelErrorCode.SYSTEM_ONLY_COLUMN.code()));

        assertThatCode(() -> guard.assertNewVersionAllowed(TABLE, WriteActor.CHANGE_EXECUTOR, before, after))
                .doesNotThrowAnyException();
    }

    @Test
    @DisplayName("只改业务可变列（org_name）放行")
    void businessColumnAllowed() {
        Map<String, Object> before = snapshot("OU-A", "NORMAL");
        Map<String, Object> after = snapshot("OU-A", "NORMAL");
        after.put("org_name", "研发二部");

        assertThatCode(() -> guard.assertNewVersionAllowed(TABLE, WriteActor.BUSINESS_API, before, after))
                .doesNotThrowAnyException();
    }

    @Test
    @DisplayName("闭合 UPDATE 出现业务列 = 原地 UPDATE，必须拒绝")
    void inPlaceUpdateRejected() {
        assertThatThrownBy(() -> guard.assertClosureColumns(TABLE, Set.of("valid_to", "transaction_to", "org_name")))
                .isInstanceOfSatisfying(BizException.class,
                        ex -> assertThat(ex.getCode()).isEqualTo(KernelErrorCode.IN_PLACE_UPDATE_FORBIDDEN.code()));

        assertThatCode(() -> guard.assertClosureColumns(TABLE,
                Set.of("valid_to", "transaction_to", "record_status", "updated_at", "updated_by")))
                .doesNotThrowAnyException();
    }
}
