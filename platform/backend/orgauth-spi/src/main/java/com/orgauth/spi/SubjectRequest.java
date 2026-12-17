package com.orgauth.spi;

import java.time.Instant;

/**
 * {@link SubjectResolver} 的输入（ADR-014 E2）。
 *
 * <p><b>注意这里没有"维度"字段之外的可变声明</b>：{@code declaredDimension} 是只读事实，
 * 返回值 {@link SubjectContext} <b>根本没有维度字段</b>——扩展在类型上就无法改变
 * "本次请求按哪个维度判定"（不得改变请求声明的维度）。</p>
 *
 * @param tenantId            租户
 * @param partyId             人（party）id
 * @param actingAssignmentId  调用方显式指定的任职；null 表示未指定
 * @param asOf                业务时点
 * @param asKnownAt           认知时点
 * @param declaredDimension   请求声明的维度；只读，仅用于让扩展知道自己在什么口径下解析
 */
public record SubjectRequest(
        String tenantId,
        String partyId,
        String actingAssignmentId,
        Instant asOf,
        Instant asKnownAt,
        String declaredDimension
) {
}
