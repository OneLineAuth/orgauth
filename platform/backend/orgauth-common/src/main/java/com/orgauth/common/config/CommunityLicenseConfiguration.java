package com.orgauth.common.config;

import com.orgauth.spi.LicensePort;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.AutoConfigureOrder;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.context.annotation.Bean;
import org.springframework.core.Ordered;

/**
 * 社区版：不限制登录、无座位概念。商业版会用自己的实现覆盖它。
 *
 * <p>本类必须排在商业版 {@code LicensePortAutoConfiguration} 之后，否则
 * {@link ConditionalOnMissingBean} 会在商业实现之前抢先注册。用
 * {@link AutoConfigureOrder} 明确顺序，不引用任何商业版类（边界仍由依赖方向保证）。</p>
 */
@AutoConfiguration
@AutoConfigureOrder(Ordered.LOWEST_PRECEDENCE)
public class CommunityLicenseConfiguration {

    @Bean
    @ConditionalOnMissingBean(LicensePort.class)
    public LicensePort communityLicensePort() {
        return new LicensePort() {
            @Override
            public LoginOutcome decideLogin(String tenantId, String partyId) {
                return LoginOutcome.allow();
            }

            @Override
            public StatusView status() {
                return StatusView.community();
            }
        };
    }
}
