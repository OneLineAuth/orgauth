package com.orgauth.authz.infra;

import org.apache.ibatis.annotations.Select;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Method;
import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 统计口径的 SQL 静态护栏：不连库也能拦住"把 NULL 行过滤掉"这类静默错误。
 */
class DecisionVolumeMapperSqlTest {

    @Test
    @DisplayName("排除沙箱用 IS DISTINCT FROM（NULL 保留），不用 <>（会丢 NULL）")
    void excludesSandboxWithoutDroppingNull() throws Exception {
        Method method = DecisionVolumeMapper.class.getMethod("weeklyVolume", String.class, Instant.class);
        String sql = String.join(" ", method.getAnnotation(Select.class).value());

        assertThat(sql)
                .contains("client_id IS DISTINCT FROM 'SANDBOX'")
                .doesNotContain("client_id <> 'SANDBOX'")
                .doesNotContain("client_id != 'SANDBOX'");
        assertThat(sql)
                .as("NULL 调用方必须单独成组返回")
                .contains("client_id")
                .contains("GROUP BY 1, 2");
        assertThat(sql).as("周口径固定 UTC，避免换会话时区后漂移")
                .contains("date_trunc('week'");
    }
}
