package com.orgauth.assign.app;

import com.orgauth.assign.infra.PositionRefRow;
import com.orgauth.assign.infra.PositionReferenceMapper;
import com.orgauth.common.exception.BizException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * ADR-019 T0 / R1：封住 {@code assignment.position_id} 的"伪外键口"。
 *
 * <p>四类非法必须 400 且原因可读：不存在、跨租户（查询带 tenant_id → 查不到）、
 * 停用、跨组织。另外空值仍允许（P3：空 = 无岗位授权来源，零隐式继承）。
 */
@ExtendWith(MockitoExtension.class)
class PositionReferenceGuardTest {

    private static final String TENANT = "T-POS";
    private static final String ORG = "OU-A";
    private static final String POSITION = "190000000000000001";

    @Mock
    private PositionReferenceMapper mapper;

    private PositionReferenceGuard guard;

    @BeforeEach
    void setUp() {
        guard = new PositionReferenceGuard(mapper);
    }

    @Test
    @DisplayName("空岗位：允许，且零次查询（存量 17 条零额外查询）")
    void blankPositionIsAllowedWithoutQuery() {
        assertNull(guard.validateForAssignment(TENANT, ORG, null));
        assertNull(guard.validateForAssignment(TENANT, ORG, "  "));
        verify(mapper, never()).findCurrentById(any(), any());
    }

    @Test
    @DisplayName("非法形态（自由文本岗位名）：400，不查库")
    void nonSnowflakePositionIsRejected() {
        BizException ex = assertThrows(BizException.class,
                () -> guard.validateForAssignment(TENANT, ORG, "燃料部主任"));
        assertEquals(400, ex.getHttpStatus());
        assertTrue(ex.getDetail().contains("雪花 ID"), ex.getDetail());
        verify(mapper, never()).findCurrentById(any(), any());
    }

    @Test
    @DisplayName("岗位不存在 / 不属于当前租户：400")
    void missingPositionIsRejected() {
        when(mapper.findCurrentById(TENANT, POSITION)).thenReturn(null);

        BizException ex = assertThrows(BizException.class,
                () -> guard.validateForAssignment(TENANT, ORG, POSITION));

        assertEquals(400, ex.getHttpStatus());
        assertTrue(ex.getDetail().contains("不存在或不属于当前租户"), ex.getDetail());
    }

    @Test
    @DisplayName("岗位已停用：400，提示选择启用中的岗位")
    void inactivePositionIsRejected() {
        when(mapper.findCurrentById(TENANT, POSITION)).thenReturn(row(false, ORG));

        BizException ex = assertThrows(BizException.class,
                () -> guard.validateForAssignment(TENANT, ORG, POSITION));

        assertEquals(400, ex.getHttpStatus());
        assertTrue(ex.getDetail().contains("已停用"), ex.getDetail());
    }

    @Test
    @DisplayName("岗位所属组织与任职组织不一致：400")
    void crossOrgPositionIsRejected() {
        when(mapper.findCurrentById(TENANT, POSITION)).thenReturn(row(true, "OU-B"));

        BizException ex = assertThrows(BizException.class,
                () -> guard.validateForAssignment(TENANT, ORG, POSITION));

        assertEquals(400, ex.getHttpStatus());
        assertTrue(ex.getDetail().contains("不一致"), ex.getDetail());
    }

    @Test
    @DisplayName("合法岗位：通过并返回归一化 ID")
    void legalPositionPasses() {
        when(mapper.findCurrentById(TENANT, POSITION)).thenReturn(row(true, ORG));

        assertEquals(POSITION, guard.validateForAssignment(TENANT, ORG, " " + POSITION + " "));
    }

    @Test
    @DisplayName("导入：未知/停用/跨组织编码一律置空（不中止整批、不自动建岗位）")
    void importResolvesDanglingCodeToNull() {
        when(mapper.findCurrentByCode(TENANT, "P-UNKNOWN")).thenReturn(null);
        when(mapper.findCurrentByCode(TENANT, "P-INACTIVE")).thenReturn(row(false, ORG));
        when(mapper.findCurrentByCode(TENANT, "P-OTHER-ORG")).thenReturn(row(true, "OU-B"));

        assertNull(guard.resolveByCodeForImport(TENANT, ORG, "P-UNKNOWN"));
        assertNull(guard.resolveByCodeForImport(TENANT, ORG, "P-INACTIVE"));
        assertNull(guard.resolveByCodeForImport(TENANT, ORG, "P-OTHER-ORG"));
    }

    private static PositionRefRow row(boolean active, String orgUnitId) {
        PositionRefRow row = new PositionRefRow();
        row.setPositionId(POSITION);
        row.setOrgUnitId(orgUnitId);
        row.setActive(active);
        return row;
    }
}
