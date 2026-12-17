-- OrgAuth约束测试夹具 · 测试数据（无 DDL / 无约束 / 无策略）
--
-- 硬规则：本目录下的 SQL 只能放"数据"，不能放任何 CREATE/ALTER/GRANT。
-- 表结构、约束、索引、RLS 的唯一来源是 platform/sql/（V1-V8）。
--
-- 说明：
--   1) 本文件提供一条**可手工复用的基线数据**（租户 / 法人 / 组织 / 人员 / 视图），
--      方便在 IDE 或 psql 里手工跑排查 SQL，不是测试的前置依赖。
--   2) 全部自动化用例都在用例内部用唯一的 tenant_id 自造数据，**不依赖**本文件，
--      也不依赖 V8 seed（依赖预置数据会让测试随种子变化而变脆）。
--   3) 幂等：全部 ON CONFLICT DO NOTHING（依赖 V2/V3 的主键与唯一约束）。

-- 租户
INSERT INTO orgauth_core.tenant (tenant_id, tenant_name, policy_version, license_status, is_active)
VALUES ('T-TESTDATA', '约束测试基线租户', 1, 'ACTIVE', TRUE)
ON CONFLICT (tenant_id) DO NOTHING;

-- 法人
INSERT INTO orgauth_core.legal_entity (legal_entity_id, tenant_id, legal_name, tax_no, is_active)
VALUES ('LE-TESTDATA-A', 'T-TESTDATA', '基线测试法人A', '91310000TESTDATA01', TRUE)
ON CONFLICT (legal_entity_id) DO NOTHING;

-- 人员
INSERT INTO orgauth_core.party (party_id, tenant_id, party_code, party_type, name)
VALUES ('P-TESTDATA-01', 'T-TESTDATA', 'PC-TESTDATA-01', 'PERSON', '基线测试人员')
ON CONFLICT (party_id) DO NOTHING;

-- 视图（行政视图：只允许 EMPLOYMENT）
INSERT INTO orgauth_org.org_view_definition
    (view_id, tenant_id, view_code, view_name, allowed_org_natures, membership_carrier,
     participates_in_legal_reporting, is_active)
VALUES ('V-TESTDATA-ADMIN', 'T-TESTDATA', 'ADMIN', '基线行政视图',
        '["EMPLOYMENT"]'::jsonb, 'ASSIGNMENT', TRUE, TRUE)
ON CONFLICT (view_id) DO NOTHING;

-- 组织（一个实体节点 + 一个虚拟节点）
INSERT INTO orgauth_org.org_unit
    (org_unit_id, tenant_id, org_code, org_name, org_nature, legal_entity_id,
     lifecycle_status, record_status, version_no, valid_from, valid_to)
VALUES
    ('OU-TESTDATA-ROOT', 'T-TESTDATA', 'OC-TESTDATA-ROOT', '基线根组织', 'EMPLOYMENT',
     'LE-TESTDATA-A', 'NORMAL', 'ACTIVE', 1, '2024-01-01T00:00:00Z'::timestamptz, 'infinity'::timestamptz),
    ('OU-TESTDATA-VC', 'T-TESTDATA', 'OC-TESTDATA-VC', '基线虚拟委员会', 'VIRTUAL',
     NULL, 'NORMAL', 'ACTIVE', 1, '2024-01-01T00:00:00Z'::timestamptz, 'infinity'::timestamptz)
ON CONFLICT (org_unit_id, version_no) DO NOTHING;

-- 任职（主职）
INSERT INTO orgauth_assign.assignment
    (assignment_id, tenant_id, party_id, org_unit_id, position_id, org_nature, legal_entity_id,
     is_primary, assignment_type, record_status, version_no, valid_from, valid_to)
VALUES ('AS-TESTDATA-01', 'T-TESTDATA', 'P-TESTDATA-01', 'OU-TESTDATA-ROOT', NULL, 'EMPLOYMENT',
        'LE-TESTDATA-A', TRUE, 'PRIMARY', 'ACTIVE', 1,
        '2024-01-01T00:00:00Z'::timestamptz, 'infinity'::timestamptz)
ON CONFLICT (assignment_id, version_no) DO NOTHING;
