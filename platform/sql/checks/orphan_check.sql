-- =============================================================================
-- OrgAuth· 逻辑外键孤儿检查（orphan_check.sql）
--
-- 【强制规则】由 CI 每日执行，结果必须为 0（末行“合计”的孤儿行数必须 = 0）。
-- 背景：时态表主键为 (业务ID, version_no)，且时态表之间不建物理外键
--       （见 README §2 设计判断 ②），因此下列引用关系只能靠本脚本 + 服务层保证。
-- 判定：被引用方只要存在任一版本行即视为“不孤儿”（双时态只追加，不删除业务ID）。
-- 执行：psql -v ON_ERROR_STOP=1 -d "<conninfo>" -f checks/orphan_check.sql
-- 输出：一行一个逻辑外键 + 末行合计；样例ID 最多列 5 个，便于定位。
-- =============================================================================

-- ---------------------------------------------------------------------------
-- 角色前置校验（2026-11-05 补充）
--
-- 本检查要跨租户扫描，必须在不被 RLS 过滤的身份下运行，否则会「假通过」：
-- 只能看见当前租户的行，别的租户的孤儿根本不会出现，末行照样是 0。
-- 正确身份：orgauth_audit / orgauth_sys（BYPASSRLS）或超级用户。
-- 若当前角色没有 BYPASSRLS，这里显式告警，避免把"看不到"当成"没有"。
-- ---------------------------------------------------------------------------
DO $$
DECLARE
    v_bypass boolean;
BEGIN
    SELECT rolbypassrls INTO v_bypass FROM pg_roles WHERE rolname = current_user;
    IF v_bypass IS NOT TRUE THEN
        RAISE WARNING '当前角色 % 无 BYPASSRLS：孤儿检查可能因 RLS 过滤而假通过。请改用 orgauth_audit 或超级用户执行。', current_user;
    END IF;
END $$;

WITH c AS (
    -- 1. assignment.org_unit_id → org_unit
    SELECT 1 AS "序号",
           'assignment.org_unit_id → orgauth_org.org_unit' AS "逻辑外键",
           (SELECT count(*) FROM orgauth_assign.assignment a
             WHERE NOT EXISTS (SELECT 1 FROM orgauth_org.org_unit o
                                WHERE o.org_unit_id = a.org_unit_id)) AS "孤儿行数",
           (SELECT string_agg(s.id, ', ') FROM (
                SELECT a2.assignment_id::text AS id
                  FROM orgauth_assign.assignment a2
                 WHERE NOT EXISTS (SELECT 1 FROM orgauth_org.org_unit o2
                                    WHERE o2.org_unit_id = a2.org_unit_id)
                 LIMIT 5) s) AS "样例ID"

    UNION ALL
    -- 2. assignment.position_id → position（可空，NULL 不算孤儿）
    SELECT 2,
           'assignment.position_id → orgauth_org.position',
           (SELECT count(*) FROM orgauth_assign.assignment a
             WHERE a.position_id IS NOT NULL
               AND NOT EXISTS (SELECT 1 FROM orgauth_org.position p
                                WHERE p.position_id = a.position_id)),
           (SELECT string_agg(s.id, ', ') FROM (
                SELECT a2.assignment_id::text AS id
                  FROM orgauth_assign.assignment a2
                 WHERE a2.position_id IS NOT NULL
                   AND NOT EXISTS (SELECT 1 FROM orgauth_org.position p2
                                    WHERE p2.position_id = a2.position_id)
                 LIMIT 5) s)

    UNION ALL
    -- 3. org_membership.org_unit_id → org_unit
    SELECT 3,
           'org_membership.org_unit_id → orgauth_org.org_unit',
           (SELECT count(*) FROM orgauth_assign.org_membership m
             WHERE NOT EXISTS (SELECT 1 FROM orgauth_org.org_unit o
                                WHERE o.org_unit_id = m.org_unit_id)),
           (SELECT string_agg(s.id, ', ') FROM (
                SELECT m2.membership_id::text AS id
                  FROM orgauth_assign.org_membership m2
                 WHERE NOT EXISTS (SELECT 1 FROM orgauth_org.org_unit o2
                                    WHERE o2.org_unit_id = m2.org_unit_id)
                 LIMIT 5) s)

    UNION ALL
    -- 4. reporting_relationship.sub_assignment_id → assignment
    SELECT 4,
           'reporting_relationship.sub_assignment_id → orgauth_assign.assignment',
           (SELECT count(*) FROM orgauth_assign.reporting_relationship r
             WHERE NOT EXISTS (SELECT 1 FROM orgauth_assign.assignment a
                                WHERE a.assignment_id = r.sub_assignment_id)),
           (SELECT string_agg(s.id, ', ') FROM (
                SELECT r2.relationship_id::text AS id
                  FROM orgauth_assign.reporting_relationship r2
                 WHERE NOT EXISTS (SELECT 1 FROM orgauth_assign.assignment a2
                                    WHERE a2.assignment_id = r2.sub_assignment_id)
                 LIMIT 5) s)

    UNION ALL
    -- 5. reporting_relationship.sup_assignment_id → assignment
    SELECT 5,
           'reporting_relationship.sup_assignment_id → orgauth_assign.assignment',
           (SELECT count(*) FROM orgauth_assign.reporting_relationship r
             WHERE NOT EXISTS (SELECT 1 FROM orgauth_assign.assignment a
                                WHERE a.assignment_id = r.sup_assignment_id)),
           (SELECT string_agg(s.id, ', ') FROM (
                SELECT r2.relationship_id::text AS id
                  FROM orgauth_assign.reporting_relationship r2
                 WHERE NOT EXISTS (SELECT 1 FROM orgauth_assign.assignment a2
                                    WHERE a2.assignment_id = r2.sup_assignment_id)
                 LIMIT 5) s)

    UNION ALL
    -- 6. org_hierarchy.parent_id → org_unit（根节点 NULL 不算孤儿）
    SELECT 6,
           'org_hierarchy.parent_id → orgauth_org.org_unit',
           (SELECT count(*) FROM orgauth_org.org_hierarchy h
             WHERE h.parent_id IS NOT NULL
               AND NOT EXISTS (SELECT 1 FROM orgauth_org.org_unit o
                                WHERE o.org_unit_id = h.parent_id)),
           (SELECT string_agg(s.id, ', ') FROM (
                SELECT h2.hierarchy_id::text AS id
                  FROM orgauth_org.org_hierarchy h2
                 WHERE h2.parent_id IS NOT NULL
                   AND NOT EXISTS (SELECT 1 FROM orgauth_org.org_unit o2
                                    WHERE o2.org_unit_id = h2.parent_id)
                 LIMIT 5) s)

    UNION ALL
    -- 7. org_hierarchy.child_id → org_unit
    SELECT 7,
           'org_hierarchy.child_id → orgauth_org.org_unit',
           (SELECT count(*) FROM orgauth_org.org_hierarchy h
             WHERE NOT EXISTS (SELECT 1 FROM orgauth_org.org_unit o
                                WHERE o.org_unit_id = h.child_id)),
           (SELECT string_agg(s.id, ', ') FROM (
                SELECT h2.hierarchy_id::text AS id
                  FROM orgauth_org.org_hierarchy h2
                 WHERE NOT EXISTS (SELECT 1 FROM orgauth_org.org_unit o2
                                    WHERE o2.org_unit_id = h2.child_id)
                 LIMIT 5) s)

    UNION ALL
    -- 8. role_assignment.carrier_id（carrier_type=ASSIGNMENT）→ assignment
    SELECT 8,
           'role_assignment.carrier_id[ASSIGNMENT] → orgauth_assign.assignment',
           (SELECT count(*) FROM orgauth_authz.role_assignment ra
             WHERE ra.carrier_type = 'ASSIGNMENT'
               AND NOT EXISTS (SELECT 1 FROM orgauth_assign.assignment a
                                WHERE a.assignment_id = ra.carrier_id)),
           (SELECT string_agg(s.id, ', ') FROM (
                SELECT ra2.role_assignment_id::text AS id
                  FROM orgauth_authz.role_assignment ra2
                 WHERE ra2.carrier_type = 'ASSIGNMENT'
                   AND NOT EXISTS (SELECT 1 FROM orgauth_assign.assignment a2
                                    WHERE a2.assignment_id = ra2.carrier_id)
                 LIMIT 5) s)

    UNION ALL
    -- 9. role_assignment.carrier_id（carrier_type=ORG_MEMBERSHIP）→ org_membership
    SELECT 9,
           'role_assignment.carrier_id[ORG_MEMBERSHIP] → orgauth_assign.org_membership',
           (SELECT count(*) FROM orgauth_authz.role_assignment ra
             WHERE ra.carrier_type = 'ORG_MEMBERSHIP'
               AND NOT EXISTS (SELECT 1 FROM orgauth_assign.org_membership m
                                WHERE m.membership_id = ra.carrier_id)),
           (SELECT string_agg(s.id, ', ') FROM (
                SELECT ra2.role_assignment_id::text AS id
                  FROM orgauth_authz.role_assignment ra2
                 WHERE ra2.carrier_type = 'ORG_MEMBERSHIP'
                   AND NOT EXISTS (SELECT 1 FROM orgauth_assign.org_membership m2
                                    WHERE m2.membership_id = ra2.carrier_id)
                 LIMIT 5) s)

    UNION ALL
    -- 10. org_change_mapping.source_id → 按 entity_type 分派（ORG/ASSIGNMENT/POSITION/ROLE）
    SELECT 10,
           'org_change_mapping.source_id[按 entity_type] → 对应实体表',
           (SELECT count(*) FROM orgauth_org.org_change_mapping cm
             WHERE (cm.entity_type = 'ORG'
                    AND NOT EXISTS (SELECT 1 FROM orgauth_org.org_unit u WHERE u.org_unit_id = cm.source_id))
                OR (cm.entity_type = 'ASSIGNMENT'
                    AND NOT EXISTS (SELECT 1 FROM orgauth_assign.assignment a WHERE a.assignment_id = cm.source_id))
                OR (cm.entity_type = 'POSITION'
                    AND NOT EXISTS (SELECT 1 FROM orgauth_org.position p WHERE p.position_id = cm.source_id))
                OR (cm.entity_type = 'ROLE'
                    AND NOT EXISTS (SELECT 1 FROM orgauth_authz.role r WHERE r.role_id = cm.source_id))),
           (SELECT string_agg(s.id, ', ') FROM (
                SELECT cm2.mapping_id::text AS id
                  FROM orgauth_org.org_change_mapping cm2
                 WHERE (cm2.entity_type = 'ORG'
                        AND NOT EXISTS (SELECT 1 FROM orgauth_org.org_unit u2 WHERE u2.org_unit_id = cm2.source_id))
                    OR (cm2.entity_type = 'ASSIGNMENT'
                        AND NOT EXISTS (SELECT 1 FROM orgauth_assign.assignment a2 WHERE a2.assignment_id = cm2.source_id))
                    OR (cm2.entity_type = 'POSITION'
                        AND NOT EXISTS (SELECT 1 FROM orgauth_org.position p2 WHERE p2.position_id = cm2.source_id))
                    OR (cm2.entity_type = 'ROLE'
                        AND NOT EXISTS (SELECT 1 FROM orgauth_authz.role r2 WHERE r2.role_id = cm2.source_id))
                 LIMIT 5) s)

    UNION ALL
    -- 11. org_change_mapping.target_id → 按 entity_type 分派
    SELECT 11,
           'org_change_mapping.target_id[按 entity_type] → 对应实体表',
           (SELECT count(*) FROM orgauth_org.org_change_mapping cm
             WHERE (cm.entity_type = 'ORG'
                    AND NOT EXISTS (SELECT 1 FROM orgauth_org.org_unit u WHERE u.org_unit_id = cm.target_id))
                OR (cm.entity_type = 'ASSIGNMENT'
                    AND NOT EXISTS (SELECT 1 FROM orgauth_assign.assignment a WHERE a.assignment_id = cm.target_id))
                OR (cm.entity_type = 'POSITION'
                    AND NOT EXISTS (SELECT 1 FROM orgauth_org.position p WHERE p.position_id = cm.target_id))
                OR (cm.entity_type = 'ROLE'
                    AND NOT EXISTS (SELECT 1 FROM orgauth_authz.role r WHERE r.role_id = cm.target_id))),
           (SELECT string_agg(s.id, ', ') FROM (
                SELECT cm2.mapping_id::text AS id
                  FROM orgauth_org.org_change_mapping cm2
                 WHERE (cm2.entity_type = 'ORG'
                        AND NOT EXISTS (SELECT 1 FROM orgauth_org.org_unit u2 WHERE u2.org_unit_id = cm2.target_id))
                    OR (cm2.entity_type = 'ASSIGNMENT'
                        AND NOT EXISTS (SELECT 1 FROM orgauth_assign.assignment a2 WHERE a2.assignment_id = cm2.target_id))
                    OR (cm2.entity_type = 'POSITION'
                        AND NOT EXISTS (SELECT 1 FROM orgauth_org.position p2 WHERE p2.position_id = cm2.target_id))
                    OR (cm2.entity_type = 'ROLE'
                        AND NOT EXISTS (SELECT 1 FROM orgauth_authz.role r2 WHERE r2.role_id = cm2.target_id))
                 LIMIT 5) s)

    UNION ALL
    -- 12. role_assignment.carrier_id（carrier_type=POSITION）→ position
    --     ADR-019 D1：POSITION 只是第三种载体，不建独立表；载体是"真引用"，
    --     指向不存在的岗位即孤儿（离线校验可跨 schema，不属判定路径）。
    SELECT 12,
           'role_assignment.carrier_id[POSITION] → orgauth_org.position',
           (SELECT count(*) FROM orgauth_authz.role_assignment ra
             WHERE ra.carrier_type = 'POSITION'
               AND NOT EXISTS (SELECT 1 FROM orgauth_org.position p
                                WHERE p.tenant_id = ra.tenant_id
                                  AND p.position_id = ra.carrier_id)),
           (SELECT string_agg(s.id, ', ') FROM (
                SELECT ra2.role_assignment_id::text AS id
                  FROM orgauth_authz.role_assignment ra2
                 WHERE ra2.carrier_type = 'POSITION'
                   AND NOT EXISTS (SELECT 1 FROM orgauth_org.position p2
                                    WHERE p2.tenant_id = ra2.tenant_id
                                      AND p2.position_id = ra2.carrier_id)
                 LIMIT 5) s)
)
SELECT "序号", "逻辑外键", "孤儿行数", "样例ID"
FROM c
UNION ALL
SELECT 99, '合计（CI 断言：必须为 0）', sum("孤儿行数"), NULL
FROM c
ORDER BY "序号";
