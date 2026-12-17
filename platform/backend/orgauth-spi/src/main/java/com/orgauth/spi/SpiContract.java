package com.orgauth.spi;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * SPI 契约版本（ADR-014 §3）。
 *
 * <p>L3 外挂包的 {@code extension.yaml.contract_version} <b>主版本必须与本注解的值相等</b>，
 * 否则拒绝加载（{@code INCOMPATIBLE}）。<b>不猜兼容、不做降级适配</b>：
 * 猜兼容的代价是扩展在运行期以旧语义参与判定，而这件事没有任何测试能发现。</p>
 *
 * <p>接口只增不改：新增方法必须是 {@code default} 方法，主版本才不用动。</p>
 */
@Documented
@Retention(RetentionPolicy.RUNTIME)
@Target(ElementType.TYPE)
public @interface SpiContract {

    /** 契约主版本。同一主版本内保证二进制兼容。 */
    String version() default "1.0";
}
