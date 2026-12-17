package com.orgauth.org.app;

/**
 * 岗位管理列表项（管理端 DTO）。
 *
 * <p>{@code inPostCount} 只统计当前生效任职；空岗位为 0。{@code jobFamily} 仅展示，
 * 不参与任何判定（ADR-019 §9 / I2：给机制不给语义）。</p>
 */
public record PositionView(
        String positionId,
        String positionCode,
        String positionName,
        String orgUnitId,
        String orgUnitName,
        String jobFamily,
        boolean active,
        long inPostCount
) {
}
