package com.orgauth.org;

import com.orgauth.common.temporal.TemporalColumnPolicy;
import com.orgauth.common.temporal.TemporalProperties;
import com.orgauth.org.domain.LifecycleStatus;
import com.orgauth.org.domain.OrgUnit;
import com.orgauth.org.domain.OrgUnitNature;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.ConfigurationPropertySources;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.env.PropertySource;
import org.springframework.core.io.ClassPathResource;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * "配置的不可变列必须真的被校验"测试。
 *
 * <p><b>为什么需要它：</b>
 * {@code TemporalWriteGuard} 的设计是 fail-open —— 配置里写了某列，
 * 但实体快照里没有这个 key 时，守卫会跳过（因为拿不到值）。
 * 这个设计保证了不会误伤，但代价是"配置写错列名 = 静默失去保护"。
 * 本测试把这条风险锁在 CI：从 application.yml 真读配置，再与实体快照的 key 集比对。
 *
 * <p>这也是唯一一处"测试直接读生产配置文件"的地方 —— 因为它要验证的正是配置与代码的一致性。
 */
class OrgUnitColumnPolicyTest {

    @Test
    @DisplayName("application.yml 中的 org_unit 列规则，必须全部能在实体快照中找到")
    void configuredColumnsExistInSnapshot() throws Exception {
        List<PropertySource<?>> sources = new YamlPropertySourceLoader()
                .load("application", new ClassPathResource("application.yml"));
        Binder binder = new Binder(ConfigurationPropertySources.from(sources));

        TemporalProperties properties = binder
                .bind("orgauth.temporal", Bindable.of(TemporalProperties.class))
                .orElseThrow(() -> new AssertionError("orgauth.temporal 配置缺失"));

        TemporalColumnPolicy policy = properties.toPolicy();
        assertThat(policy.isKnownTable("org_unit")).as("org_unit 必须登记列可变性规则").isTrue();

        OrgUnit sample = OrgUnit.create("1001", "OU-A", "研发一部",
                OrgUnitNature.EMPLOYMENT, "LE01", null, "{}");
        sample.setLifecycleStatus(LifecycleStatus.NORMAL);
        Map<String, Object> snapshot = sample.columnSnapshot();

        assertThat(snapshot.keySet())
                .as("配置中的永不可变列必须出现在快照里，否则守卫会静默跳过")
                .containsAll(policy.immutableColumns("org_unit"));
        assertThat(snapshot.keySet())
                .as("配置中的仅系统可写列必须出现在快照里")
                .containsAll(policy.systemOnlyColumns("org_unit"));

        // 反向保护：时态列不应被登记为"业务不可变列"，否则正常的新版本写入会被误拒
        assertThat(policy.immutableColumns("org_unit"))
                .doesNotContain("valid_from", "valid_to", "transaction_from", "transaction_to");
    }
}
