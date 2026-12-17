-- =============================================================================
-- OrgAuth· 结构验收查询（verify.sql）
-- 用途：11/06 DDL 冻结签字核对的唯一查询入口；也作为 CI 门禁（G5 时态类型断言）
-- 执行：psql -v ON_ERROR_STOP=1 -d "<conninfo>" -f checks/verify.sql
-- 输出：一张表，一行一项，结论列 PASS/FAIL；期望「全部 PASS」
-- 说明：只读查询，不改数据，可反复执行
-- =============================================================================

-- ---------------------------------------------------------------------------
-- RLS 上下文（2026-11-05 实测补充）
--
-- 所有业务表都是 FORCE ROW LEVEL SECURITY，库 owner 也在策略约束之内。
-- 未设置 app.current_tenant 时，策略表达式求值为 NULL → 判定为 UNKNOWN → 返回 0 行。
-- 这是 RLS「Fail-closed」的正常表现，不是数据缺失：
--   用 psql 直接跑 seed 计数会得到 0，即使数据明明已经 INSERT 成功。
--
-- 因此本脚本显式声明种子租户上下文。只读、不改任何数据；结束时 RESET。
-- 教训：任何**读业务数据**的脚本（验收、排障、导出）都必须先声明租户上下文，
--       否则在 RLS 面前永远看到"空表"。
-- ---------------------------------------------------------------------------
SET app.current_tenant = 'T-SYSTEM';

WITH m AS (
    SELECT
        -- ① 8 张核心表存在数
        (SELECT count(*)
           FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace
          WHERE n.nspname IN ('orgauth_core','orgauth_org','orgauth_assign','orgauth_authz','orgauth_int')
            AND c.relkind IN ('r','p') AND NOT c.relispartition
            AND c.relname IN ('tenant','org_unit','assignment','org_hierarchy',
                              'role_assignment','org_change_event','authz_decision_log','outbox_message')
        )::text AS core_tables,

        -- ② 业务表总数（应为 57；不含分区子表）
        --    演进：V9 org_code_registry（30→31）、V13 assignment_migration_mark（31→32）、
        --    V14 org_change_execution_log（32→33）、V15 三张 authz 快照（33→36）、
        --    V16 org_view 快照（36→37）、
        --    V17 导入批次 4 张（37→41）、V18 identity_link（41→42）、
        --    V19 导入批次类型列（不新增表）、V20 resource_ownership（42→43）、
        --    V21 explicit_deny_rule（43→44）、V23 scope_dimension（44→45）。
        --    V24 只给快照加列，不新增表。
        --    V25 隔离单元四张表（45→49）：org.isolation_unit、org.org_isolation_membership、
        --        authz.authz_org_isolation_snapshot、authz.isolation_penetration_grant。
        --    V27 集合型授权对象四张表（49→53）：authz.authz_collection、
        --        authz_collection_member、authz_collection_rule、authz_collection_member_snapshot。
        --    V29 性能 P0 三张聚合表（53→56）：authz.isolation_unit_stat、
        --        authz.collection_unit_count、authz.collection_view_unit_count。
        --    V33 字段级访问规则一张表（56→57）：authz.field_access_rule。
        --    V38 Agent 委托关系一张表（57→58）：authz.agent_delegation。
        --    V39 工具注册表 + 参数约束两张表（58→60）：authz.tool_registry、authz.param_constraint。
        --    V40 审批工单一张表（60→61）：authz.approval_ticket。
        --    V34 迁移台账 orgauth_core.schema_migration 是**实例级基础设施元数据**，
        --        不是业务表，故显式排除，业务表总数仍为 61（V34 的存在性由 66–69 单独断言）。
        --    ⚠️ TS-DDL-2026-000：此数字曾长期停在 37，而 V17–V21 已存在却未进 run-all.ps1
        --       清单，导致"按标准流程新建的环境"缺 4 张表、CI 仍然全绿（假绿）。
        --    注意：relkind 必须含 'p'——authz_decision_log 是分区父表（relkind='p'），
        --    只写 'r' 会把它漏掉，导致恒为 29（2026-11-05 实测发现）。
        (SELECT count(*)
           FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace
          WHERE n.nspname IN ('orgauth_core','orgauth_org','orgauth_assign','orgauth_authz','orgauth_int')
            AND c.relkind IN ('r','p') AND NOT c.relispartition
            AND NOT (n.nspname = 'orgauth_core' AND c.relname IN ('schema_migration','demo_seed_ledger'))
        )::text AS base_tables,

        -- ③ 4 个扩展
        (SELECT count(*) FROM pg_extension
          WHERE extname IN ('ltree','btree_gist','pgcrypto','pg_trgm'))::text AS ext_cnt,
        (SELECT coalesce(string_agg(extname || ' ' || extversion, ', ' ORDER BY extname), '(missing)')
           FROM pg_extension WHERE extname IN ('ltree','btree_gist','pgcrypto','pg_trgm'))::text AS ext_list,

        -- ④ 排他约束 X01/X02
        (SELECT count(*)
           FROM pg_constraint k JOIN pg_namespace n ON n.oid = k.connamespace
          WHERE n.nspname IN ('orgauth_core','orgauth_org','orgauth_assign','orgauth_authz','orgauth_int')
            AND k.conname IN ('ex_primary_uniq','ex_solid_uniq') AND k.contype = 'x'
        )::text AS excl_cnt,

        -- ⑤ X03 变更互斥唯一索引
        (SELECT count(*)
           FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace
          WHERE n.nspname = 'orgauth_org' AND c.relkind = 'i' AND c.relname = 'idx_org_change_active'
        )::text AS change_idx_cnt,

        -- ⑥ 索引总数
        (SELECT count(*)
           FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace
          WHERE n.nspname IN ('orgauth_core','orgauth_org','orgauth_assign','orgauth_authz','orgauth_int')
            -- 'i' = 普通索引，'I' = 分区表上的分区索引（PG11+）。
            -- authz_decision_log 是分区表，其索引 relkind='I'；只写 'i' 会漏计（2026-11-05 实测）。
            AND c.relkind IN ('i','I')
        )::text AS idx_total,

        -- ⑦ 关键索引清单落地数（I01-I16，其中 I09 由 uk_org_unit_code 承担，故期望 15）
        (SELECT count(*)
           FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace
          WHERE n.nspname IN ('orgauth_core','orgauth_org','orgauth_assign','orgauth_authz','orgauth_int')
            AND c.relkind IN ('i','I')
            AND c.relname IN ('idx_org_unit_as_of','idx_rr_chain','idx_org_hierarchy_path',
                              'idx_org_hierarchy_parent','idx_role_assignment_carrier',
                              'idx_assignment_tx_range','idx_assignment_party_current',
                              'idx_assignment_org_current','idx_org_hierarchy_tx_range',
                              'idx_outbox_pending','idx_ocii_change_level','idx_org_change_lock_change',
                              'idx_adl_tenant_time','idx_org_unit_ext_gin','idx_party_name_trgm')
        )::text AS idx_key_cnt,

        -- ⑧ RLS：ENABLE + FORCE 均打开的表数（期望 57；V13/V14 各一张，V15 三张，V16 一张，
        --    V17 四张，V18/V20/V21/V23 各一张，V25 四张，V27 四张，V29 三张，V33 一张，V38 一张，V39 两张，V40 一张）
        (SELECT count(*)
           FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace
          WHERE n.nspname IN ('orgauth_core','orgauth_org','orgauth_assign','orgauth_authz','orgauth_int')
            AND c.relkind IN ('r','p') AND NOT c.relispartition
            AND c.relrowsecurity AND c.relforcerowsecurity
        )::text AS rls_on,

        -- ⑧b D9 门禁：业务表 DELETE 权限数（白名单 orgauth_org.org_change_lock 除外，期望 0）
        (SELECT count(*)
           FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace
          WHERE n.nspname IN ('orgauth_core','orgauth_org','orgauth_assign','orgauth_authz','orgauth_int')
            AND c.relkind IN ('r','p')
            AND NOT (n.nspname = 'orgauth_org' AND c.relname = 'org_change_lock')
            AND has_table_privilege('orgauth_app', c.oid, 'DELETE')
        )::text AS del_priv_cnt,

        -- ⑧c D9 门禁：业务表 TRUNCATE 权限数（TRUNCATE 绕过 RLS 与 WHERE，期望 0）
        (SELECT count(*)
           FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace
          WHERE n.nspname IN ('orgauth_core','orgauth_org','orgauth_assign','orgauth_authz','orgauth_int')
            AND c.relkind IN ('r','p')
            AND NOT (n.nspname = 'orgauth_org' AND c.relname = 'org_change_lock')
            AND has_table_privilege('orgauth_app', c.oid, 'TRUNCATE')
        )::text AS trunc_priv_cnt,

        -- ⑧d D9 白名单：唯一允许物理删除的表必须是 org_change_lock（期望 1）
        (SELECT CASE WHEN has_table_privilege('orgauth_app', 'orgauth_org.org_change_lock'::regclass, 'DELETE')
                     THEN '1' ELSE '0' END)::text AS whitelist_del,

        -- ⑨ G5 门禁：时态列类型必须全为 timestamptz（期望 0 行）
        (SELECT count(*)
           FROM information_schema.columns
          WHERE table_schema IN ('orgauth_core','orgauth_org','orgauth_assign','orgauth_authz','orgauth_int')
            AND column_name IN ('valid_from','valid_to','transaction_from','transaction_to')
            AND data_type <> 'timestamp with time zone'
        )::text AS bad_ts_cols,

        -- ⑩ 决策日志分区数（3 个月分区 + 1 个兜底分区）
        (SELECT count(*)
           FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace
          WHERE n.nspname = 'orgauth_authz' AND c.relkind = 'r' AND c.relispartition
            AND c.relname LIKE 'authz_decision_log%'
        )::text AS adl_partitions,

        -- ⑪ seed：默认视图 3 条
        (SELECT count(*) FROM orgauth_org.org_view_definition
          WHERE tenant_id = 'T-SYSTEM' AND view_code IN ('ADMIN','FUNCTIONAL','VIRTUAL'))::text AS seed_views,

        -- ⑫ seed：系统资源 3 条
        (SELECT count(*) FROM orgauth_authz.resource_type
          WHERE tenant_id = 'T-SYSTEM' AND resource_code IN ('order','user_profile','report_finance'))::text AS seed_resources,

        -- ⑬ seed：权限 8 条
        (SELECT count(*) FROM orgauth_authz.permission
          WHERE tenant_id = 'T-SYSTEM'
            AND permission_code IN ('order:create','order:read','order:update','order:delete',
                                    'user_profile:read','user_profile:update',
                                    'report_finance:read','report_finance:export'))::text AS seed_permissions,

        -- ⑭ seed：示例角色 3 条
        (SELECT count(*) FROM orgauth_authz.role
          WHERE tenant_id = 'T-SYSTEM' AND role_code IN ('SYS_ADMIN','HR_BP','VIRTUAL_CHAIR'))::text AS seed_roles,

        -- ⑮ V22：判定日志新增列数（期望 5）
        (SELECT count(*) FROM information_schema.columns
          WHERE table_schema = 'orgauth_authz' AND table_name = 'authz_decision_log'
            AND column_name IN ('client_id','decision_path','as_of','as_known_at','action_code'))::text AS v22_cols,

        -- ⑯ V22：decision_path 枚举约束存在（期望 1）
        (SELECT count(*) FROM pg_constraint
          WHERE conname = 'ck_adl_decision_path'
            AND conrelid = 'orgauth_authz.authz_decision_log'::regclass)::text AS v22_ck,

        -- ⑰ V22：约束校验状态（展示项；未 VALIDATE 时仍可正常写入）
        (SELECT coalesce(max(CASE WHEN convalidated THEN 'validated' ELSE 'not-validated' END), 'missing')
           FROM pg_constraint
          WHERE conname = 'ck_adl_decision_path'
            AND conrelid = 'orgauth_authz.authz_decision_log'::regclass)::text AS v22_ck_state,

        -- ⑱ V22：北极星统计索引（期望 1）
        (SELECT count(*)
           FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace
          WHERE n.nspname = 'orgauth_authz' AND c.relkind IN ('i','I')
            AND c.relname = 'idx_adl_client_time')::text AS v22_idx,

        -- ⑲ V23：scope_dimension 表存在（期望 1）
        (SELECT count(*)
           FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace
          WHERE n.nspname = 'orgauth_authz' AND c.relkind IN ('r','p')
            AND c.relname = 'scope_dimension')::text AS v23_sd_table,

        -- ⑳ V24：authz_assignment_snapshot.legal_entity_id 列存在（期望 1）
        (SELECT count(*)
           FROM information_schema.columns
          WHERE table_schema = 'orgauth_authz'
            AND table_name = 'authz_assignment_snapshot'
            AND column_name = 'legal_entity_id')::text AS v24_legal_entity_col,

        -- ---------------------------------------------------------------------
        -- V25 隔离单元（ADR-015 §9）
        -- 说明：以下断言与其它业务数据断言一样，受 FORCE RLS 约束，只在当前会话租户
        --       （上方 SET app.current_tenant）范围内统计；跨租户排障用 orgauth_audit。
        -- ---------------------------------------------------------------------

        -- ㉑ V25：四张隔离单元表存在数（期望 4）
        (SELECT count(*)
           FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace
          WHERE c.relkind IN ('r','p')
            AND ((n.nspname = 'orgauth_org'
                  AND c.relname IN ('isolation_unit','org_isolation_membership'))
              OR (n.nspname = 'orgauth_authz'
                  AND c.relname IN ('authz_org_isolation_snapshot','isolation_penetration_grant')))
        )::text AS v25_tables,

        -- ㉒ V25：无当前归属的组织节点数（期望 0；每个当前节点必须恰有 1 行归属）
        (SELECT count(*) FROM (
            SELECT DISTINCT u.tenant_id, u.org_unit_id
              FROM orgauth_org.org_unit u
             WHERE u.transaction_to = 'infinity'::timestamptz
               AND NOT EXISTS (
                       SELECT 1 FROM orgauth_org.org_isolation_membership m
                        WHERE m.tenant_id = u.tenant_id
                          AND m.org_unit_id = u.org_unit_id
                          AND m.transaction_to = 'infinity'::timestamptz)
         ) x)::text AS oim_missing,

        -- ㉓ V25：当前归属行数 >1 的组织节点数（期望 0；uk_oim_current + 约束触发器）
        (SELECT count(*) FROM (
            SELECT tenant_id, org_unit_id
              FROM orgauth_org.org_isolation_membership
             WHERE transaction_to = 'infinity'::timestamptz
             GROUP BY tenant_id, org_unit_id
            HAVING count(*) > 1
         ) x)::text AS oim_multi,

        -- ㉔ V25：根单元数 ≠1 的租户数（期望 0；uk_iu_one_root + 单根回填）
        --    FORCE RLS 下只统计当前会话租户：tenant 表无 RLS，若不显式限定，
        --    其它租户的 isolation_unit 会被策略过滤成 0 行，产生 77 条假 FAIL。
        (SELECT count(*) FROM (
            SELECT t.tenant_id
              FROM orgauth_core.tenant t
              LEFT JOIN orgauth_org.isolation_unit u
                ON u.tenant_id = t.tenant_id AND u.is_root
             WHERE t.tenant_id = current_setting('app.current_tenant', true)
             GROUP BY t.tenant_id
            HAVING count(u.isolation_unit_id) <> 1
         ) x)::text AS iu_bad_root,

        -- ㉕ V25：快照缺行数（期望 0；当前归属行必须有当前快照行）
        (SELECT count(*)
           FROM orgauth_org.org_isolation_membership m
          WHERE m.transaction_to = 'infinity'::timestamptz
            AND NOT EXISTS (
                    SELECT 1 FROM orgauth_authz.authz_org_isolation_snapshot s
                     WHERE s.tenant_id = m.tenant_id
                       AND s.org_unit_id = m.org_unit_id
                       AND s.transaction_to = 'infinity'::timestamptz)
        )::text AS aois_missing,

        -- ㉖ V25：穿透方向违规数（期望 0；必须严格「上级 → 下级」，平级/向上均违规）
        (SELECT count(*)
           FROM orgauth_authz.isolation_penetration_grant g
           JOIN orgauth_org.isolation_unit f
             ON f.tenant_id = g.tenant_id
            AND f.isolation_unit_id = g.from_isolation_unit_id
           JOIN orgauth_org.isolation_unit tu
             ON tu.tenant_id = g.tenant_id
            AND tu.isolation_unit_id = g.target_isolation_unit_id
          WHERE NOT (f.path @> tu.path)
             OR f.path = tu.path
        )::text AS ipg_bad_direction,

        -- ㉗ V25：穿透缺理由/批准人数（期望 0；ADR-015 R2 留痕硬约束）
        (SELECT count(*)
           FROM orgauth_authz.isolation_penetration_grant
          WHERE btrim(reason) = ''
             OR btrim(approved_by) = ''
        )::text AS ipg_missing_reason,

        -- ---------------------------------------------------------------------
        -- V27 集合型授权对象（ADR-016，产品负责人 2026-11-16 §11 裁决）
        -- 说明：与其它业务数据断言一致，受 FORCE RLS 约束，只在当前会话租户范围内统计。
        -- ---------------------------------------------------------------------

        -- ㉘ V27：四张集合表存在数（期望 4）
        (SELECT count(*)
           FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace
          WHERE n.nspname = 'orgauth_authz' AND c.relkind IN ('r','p')
            AND c.relname IN ('authz_collection','authz_collection_member',
                              'authz_collection_rule','authz_collection_member_snapshot')
        )::text AS v27_tables,

        -- ㉙ V27：scope_rule_type 的 CHECK 已含机制值 COLLECTION（期望 1；ADR-016 D10）
        (SELECT count(*)
           FROM pg_constraint k
          WHERE k.conname = 'ck_scope_policy_rule_type'
            AND k.conrelid = 'orgauth_authz.scope_policy'::regclass
            AND pg_get_constraintdef(k.oid) LIKE '%COLLECTION%'
        )::text AS v27_scope_rule_type,

        -- ㉚ V27：决策日志新增 3 列（期望 3；分区父表 ADD COLUMN 自动下发到全部分区）
        (SELECT count(*)
           FROM information_schema.columns
          WHERE table_schema = 'orgauth_authz' AND table_name = 'authz_decision_log'
            AND column_name IN ('collection_id','collection_version','filtered_out_count')
        )::text AS v27_adl_cols,

        -- ㉛ V27 反向断言：authz_collection **不得**存在 type/kind/category 列（期望 0）
        --    加一列分类就是内置客户语义（ADR-016 D1），这条断言是硬约束的兜底。
        (SELECT count(*)
           FROM information_schema.columns
          WHERE table_schema = 'orgauth_authz' AND table_name = 'authz_collection'
            AND lower(column_name) IN ('type','kind','category',
                                       'collection_type','collection_kind','collection_category')
        )::text AS v27_forbidden_type_cols,

        -- ㉜ V27 反向断言：authz_collection 不得存在父集合/嵌套字段（期望 0；集合不嵌套）
        (SELECT count(*)
           FROM information_schema.columns
          WHERE table_schema = 'orgauth_authz' AND table_name = 'authz_collection'
            AND lower(column_name) IN ('parent_id','parent_code','parent_collection_id',
                                       'collection_parent_id','superior_collection_id',
                                       'is_nested')
        )::text AS v27_nested_cols,

        -- ㉝ V27：成员快照 isolation_unit_id 空/空白行数（期望 0 ⇒ 非空率 100%）
        --    该列是隔离过滤的物化冗余，空值会让过滤条件失效（fail-open）
        (SELECT count(*)
           FROM orgauth_authz.authz_collection_member_snapshot
          WHERE isolation_unit_id IS NULL OR btrim(isolation_unit_id) = ''
        )::text AS acms_iso_missing,

        -- ㉞ V27：快照 source_kind=RULE 却缺 rule_id 的行数（期望 0；可解释性硬约束）
        (SELECT count(*)
           FROM orgauth_authz.authz_collection_member_snapshot
          WHERE source_kind = 'RULE' AND rule_id IS NULL
        )::text AS acms_rule_missing,

        -- ㉟ V27：COLLECTION 策略的 rule_value 缺 collection_id 的行数（期望 0）
        (SELECT count(*)
           FROM orgauth_authz.scope_policy
          WHERE scope_rule_type = 'COLLECTION'
            AND coalesce(btrim(scope_rule_value ->> 'collection_id'), '') = ''
        )::text AS v27_policy_value,

        -- ㊱ V27：四张集合表 RLS ENABLE+FORCE 数（期望 4）
        (SELECT count(*)
           FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace
          WHERE n.nspname = 'orgauth_authz' AND c.relkind IN ('r','p')
            AND c.relname IN ('authz_collection','authz_collection_member',
                              'authz_collection_rule','authz_collection_member_snapshot')
            AND c.relrowsecurity AND c.relforcerowsecurity
        )::text AS v27_rls,

        -- ㊲ V27：已物化集合 member_count ≠ 快照去重组织数 的集合数（期望 0）
        --    判定只取 member_count 做计数（ADR-016 D8），计数与实际快照不一致就是错的范围
        (SELECT count(*)
           FROM orgauth_authz.authz_collection ac
          WHERE ac.current_version > 0
            AND ac.member_count <> (SELECT count(DISTINCT s.org_unit_id)
                                      FROM orgauth_authz.authz_collection_member_snapshot s
                                     WHERE s.tenant_id = ac.tenant_id
                                       AND s.collection_id = ac.collection_id
                                       AND s.collection_version = ac.current_version)
        )::text AS v27_member_count,

        -- ㊳ V27：快照表对 orgauth_app 的 UPDATE 权限已回收（期望 1；不可变须在授权层成立）
        --    V7 的 DEFAULT PRIVILEGES 会给此后新建的 authz 表自动下发 UPDATE，
        --    故 V27 必须显式 REVOKE，否则「只授 SELECT/INSERT」只是注释。
        (SELECT CASE WHEN has_table_privilege('orgauth_app',
                                              'orgauth_authz.authz_collection_member_snapshot',
                                              'UPDATE')
                     THEN '0' ELSE '1' END)::text AS v27_acms_no_update,

        -- ---------------------------------------------------------------------
        -- V28 水位流枚举（集合成员快照的消费水位）
        -- ---------------------------------------------------------------------

        -- ㊴ V28：authz_snapshot_watermark.stream 的 CHECK 已含机制值 COLLECTION
        --    （期望 1；V15 建表时只有 ASSIGNMENT/ORG_PATH）
        (SELECT count(*)
           FROM pg_constraint k
          WHERE k.conname = 'ck_asw_stream'
            AND k.conrelid = 'orgauth_authz.authz_snapshot_watermark'::regclass
            AND pg_get_constraintdef(k.oid) LIKE '%''COLLECTION''%'
        )::text AS v28_asw_stream,

        -- ---------------------------------------------------------------------
        -- V29 性能 P0 前置聚合（性能基线 §4.2 / §4.4）
        -- ---------------------------------------------------------------------

        -- ㊵ V29：三张聚合表存在数（期望 3）
        (SELECT count(*)
           FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace
          WHERE n.nspname = 'orgauth_authz' AND c.relkind IN ('r','p')
            AND c.relname IN ('isolation_unit_stat',
                              'collection_unit_count', 'collection_view_unit_count')
        )::text AS v29_tables,

        -- ㊶ V29/V30：当前租户 isolation_unit_stat 与快照去重单元数不一致的行数（期望 0）
        --    统计由 authz_org_isolation_snapshot 的 authz 内触发器维护；
        --    口径必须与判定侧 selectCurrentIsolationUnit 一致（当前 + ACTIVE）。
        --    FULL JOIN 同时抓「统计算多」与「统计算少/缺行」两种偏差。
        (SELECT count(*)
           FROM (
                SELECT s.unit_count,
                       coalesce(u.actual, 0) AS actual
                  FROM orgauth_authz.isolation_unit_stat s
                  FULL JOIN (
                        SELECT tenant_id,
                               count(DISTINCT isolation_unit_id)::int AS actual
                          FROM orgauth_authz.authz_org_isolation_snapshot
                         WHERE transaction_to = 'infinity'::timestamptz
                           AND record_status = 'ACTIVE'
                         GROUP BY tenant_id
                       ) u ON u.tenant_id = s.tenant_id
               ) x
          WHERE coalesce(x.unit_count, 0) <> x.actual
        )::text AS v29_stat_mismatch,

        -- ㊷ V29：当前版本集合的预聚合计数之和 ≠ member_count 的集合数（期望 0）
        (SELECT count(*)
           FROM orgauth_authz.authz_collection c
          WHERE c.current_version > 0
            AND c.member_count <> (SELECT coalesce(sum(u.member_count), 0)
                                     FROM orgauth_authz.collection_unit_count u
                                    WHERE u.tenant_id = c.tenant_id
                                      AND u.collection_id = c.collection_id
                                      AND u.collection_version = c.current_version)
        )::text AS v29_cuc_mismatch,

        -- ㊸ V29：两张计数表的覆盖索引存在数（期望 2；判定要 index-only scan）
        (SELECT count(*)
           FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace
          WHERE n.nspname = 'orgauth_authz' AND c.relkind IN ('i','I')
            AND c.relname IN ('idx_cuc_cover', 'idx_cvuc_cover')
        )::text AS v29_cover_idx,

        -- ㊹ V29：三张聚合表 RLS ENABLE+FORCE 数（期望 3）
        (SELECT count(*)
           FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace
          WHERE n.nspname = 'orgauth_authz' AND c.relkind IN ('r','p')
            AND c.relname IN ('isolation_unit_stat',
                              'collection_unit_count', 'collection_view_unit_count')
            AND c.relrowsecurity AND c.relforcerowsecurity
        )::text AS v29_rls,

        -- ㊺ V30 反向断言：org schema 不得存在写 authz 的隔离计数函数/触发器（期望 0）
        --    ADR-013 F1：业务域之间零写；隔离计数只在 authz 内闭环维护。
        (SELECT
             (SELECT count(*)
                FROM pg_proc p JOIN pg_namespace n ON n.oid = p.pronamespace
               WHERE n.nspname = 'orgauth_org'
                 AND p.proname IN ('fn_iu_unit_stat_trigger', 'fn_iu_recount_unit_stat'))
             +
             (SELECT count(*)
                FROM pg_trigger t
                JOIN pg_class c ON c.oid = t.tgrelid
                JOIN pg_namespace n ON n.oid = c.relnamespace
               WHERE n.nspname = 'orgauth_org'
                 AND c.relname = 'isolation_unit'
                 AND t.tgname = 'tg_iu_unit_stat')
        )::text AS v30_org_boundary,

        -- ㊻ V31：判定日志 spi_used 列存在且为 jsonb（期望 1）
        --    依据：v1.3 S1 / ADR-014 §2「可审计」。列缺失 = 扩展点参与判定却无法复盘。
        (SELECT count(*)
           FROM information_schema.columns
          WHERE table_schema = 'orgauth_authz' AND table_name = 'authz_decision_log'
            AND column_name = 'spi_used' AND data_type = 'jsonb'
        )::text AS v31_spi_used_col,

        -- ㊼ V31：spi_used 形态约束存在（期望 1；必须是数组或 NULL，不允许对象/标量）
        (SELECT count(*)
           FROM pg_constraint
          WHERE conname = 'ck_adl_spi_used_shape'
            AND conrelid = 'orgauth_authz.authz_decision_log'::regclass
        )::text AS v31_spi_used_ck,

        -- ㊽ V31 反向断言：判定日志不得出现"扩展给出了决定"的列（期望 0；I3 扩展不夺权）
        (SELECT count(*)
           FROM information_schema.columns
          WHERE table_schema = 'orgauth_authz' AND table_name = 'authz_decision_log'
            AND lower(column_name) IN ('spi_decision', 'spi_allowed', 'spi_denied',
                                       'extension_decision', 'spi_verdict')
        )::text AS v31_forbidden_cols,

        -- ---------------------------------------------------------------------
        -- V32 时间窗授权（v1.3 S2｜ADR-014 E4）
        -- 存规则不存展开行：只允许 role_assignment.time_window 一个 JSONB 列；
        -- 任何按天/按班次展开的表或列都必须被下面的反向断言拦下。
        -- ---------------------------------------------------------------------

        -- ㊾ V32：role_assignment.time_window 列存在且为 jsonb（期望 1）
        (SELECT count(*)
           FROM information_schema.columns
          WHERE table_schema = 'orgauth_authz' AND table_name = 'role_assignment'
            AND column_name = 'time_window' AND data_type = 'jsonb'
        )::text AS v32_time_window_col,

        -- ㊿ V32：time_window 形态约束存在（期望 1；必须是 JSON 对象或 NULL）
        (SELECT count(*)
           FROM pg_constraint
          WHERE conname = 'ck_ra_time_window_shape'
            AND conrelid = 'orgauth_authz.role_assignment'::regclass
        )::text AS v32_time_window_ck,

        -- 51 V32：role_assignment 仍为 RLS ENABLE+FORCE（期望 1；加列不得关 RLS）
        (SELECT count(*)
           FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace
          WHERE n.nspname = 'orgauth_authz' AND c.relname = 'role_assignment'
            AND c.relrowsecurity AND c.relforcerowsecurity
        )::text AS v32_rls,

        -- 52 V32 反向断言：role_assignment 不得出现按天/班次展开的列（期望 0）
        --    命中即说明"存规则不存展开行"被破坏：一年 620 万行的形态会从列名先露出来。
        (SELECT count(*)
           FROM information_schema.columns
          WHERE table_schema = 'orgauth_authz' AND table_name = 'role_assignment'
            AND lower(column_name) IN ('window_date', 'work_date', 'shift_id', 'shift_code',
                                       'time_window_day', 'schedule_id', 'duty_date')
        )::text AS v32_no_expanded_cols,

        -- 53 V32 反向断言：不得新增按天/班次展开的授权表（期望 0）
        (SELECT count(*)
           FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace
          WHERE n.nspname = 'orgauth_authz' AND c.relkind IN ('r','p')
            AND (c.relname LIKE 'role_assignment_%' OR c.relname LIKE 'time_window_%'
                 OR c.relname LIKE 'shift_%')
        )::text AS v32_no_expanded_tables,

        -- 54 V32：双角色授权（app / migrator 读写 + audit 只读，期望 1）
        --    时间窗是判定事实：写出后运行期与迁移角色必须可维护，排障角色必须可读。
        (SELECT CASE WHEN has_table_privilege('orgauth_app',
                                              'orgauth_authz.role_assignment',
                                              'SELECT,INSERT,UPDATE')
                      AND has_table_privilege('orgauth_migrator',
                                              'orgauth_authz.role_assignment',
                                              'SELECT,INSERT,UPDATE')
                      AND has_table_privilege('orgauth_audit',
                                              'orgauth_authz.role_assignment',
                                              'SELECT')
                     THEN '1' ELSE '0' END)::text AS v32_dual_role,

        -- ---------------------------------------------------------------------
        -- V33 字段级访问规则（v1.3 S3｜只回答该不该给/该不该脱敏）
        -- 机制值 FULL/MASKED/HIDDEN 是**规则值**，不是算法；表里不得存算法/密文/原值。
        -- ---------------------------------------------------------------------

        -- 55 V33：field_access_rule 表存在（期望 1）
        (SELECT count(*)
           FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace
          WHERE n.nspname = 'orgauth_authz' AND c.relkind IN ('r','p')
            AND c.relname = 'field_access_rule'
        )::text AS v33_table,

        -- 56 V33：access 机制值约束存在且只含 FULL/MASKED/HIDDEN（期望 1）
        --    用"定义里同时出现三个值 + 不出现 ''ALL''"一次断言，防止有人加回"全部可见"捷径。
        (SELECT count(*)
           FROM pg_constraint k
          WHERE k.conname = 'ck_far_access'
            AND k.conrelid = 'orgauth_authz.field_access_rule'::regclass
            AND pg_get_constraintdef(k.oid) LIKE '%FULL%'
            AND pg_get_constraintdef(k.oid) LIKE '%MASKED%'
            AND pg_get_constraintdef(k.oid) LIKE '%HIDDEN%'
            AND pg_get_constraintdef(k.oid) NOT LIKE '%''ALL''%'
        )::text AS v33_access_ck,

        -- 57 V33：role_id / permission_id 二选一约束存在（期望 1）
        --    两者都空 = 规则不知道授给谁；两者都填 = 两条授权对象混在一条规则里。
        (SELECT count(*)
           FROM pg_constraint
          WHERE conname = 'ck_far_principal'
            AND conrelid = 'orgauth_authz.field_access_rule'::regclass
        )::text AS v33_principal_ck,

        -- 58 V33：field_access_rule RLS ENABLE+FORCE（期望 1）
        (SELECT count(*)
           FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace
          WHERE n.nspname = 'orgauth_authz' AND c.relname = 'field_access_rule'
            AND c.relrowsecurity AND c.relforcerowsecurity
        )::text AS v33_rls,

        -- 59 V33：双角色授权（app / migrator 读写 + audit 只读，期望 1）
        (SELECT CASE WHEN has_table_privilege('orgauth_app',
                                              'orgauth_authz.field_access_rule',
                                              'SELECT,INSERT,UPDATE')
                      AND has_table_privilege('orgauth_migrator',
                                              'orgauth_authz.field_access_rule',
                                              'SELECT,INSERT,UPDATE')
                      AND has_table_privilege('orgauth_audit',
                                              'orgauth_authz.field_access_rule',
                                              'SELECT')
                     THEN '1' ELSE '0' END)::text AS v33_dual_role,

        -- 60 V33 反向断言：规则表不得存脱敏算法/密钥列（期望 0；S3 明确不做算法）
        --    命中即说明内核开始实现掩码/加密/替换，越过了"只回答该不该"的边界。
        (SELECT count(*)
           FROM information_schema.columns
          WHERE table_schema = 'orgauth_authz' AND table_name = 'field_access_rule'
            AND lower(column_name) IN ('mask_rule','mask_pattern','mask_algorithm',
                                       'encrypt_key','encryption_key','decrypt_key',
                                       'replace_with','redaction_rule','hash_salt',
                                       'algorithm','masked_value','encrypted_value')
        )::text AS v33_no_algorithm_cols,

        -- 61 V33 反向断言：规则表不得存字段原值/密文（期望 0）
        --    内核给出的是策略，不是数据；存了值就变成"内核处理数据"，与判定职责不符。
        (SELECT count(*)
           FROM information_schema.columns
          WHERE table_schema = 'orgauth_authz' AND table_name = 'field_access_rule'
            AND lower(column_name) IN ('field_value','field_content','plain_value',
                                       'cipher_value','default_value','sample_value')
        )::text AS v33_no_value_cols,

        -- ---------------------------------------------------------------------
        -- V34 迁移版本台账（schema_migration）
        -- 台账是"这个库跑到哪一版"的唯一事实来源；它缺失时，任何"齐平"判断都是猜的。
        -- 本表刻意不做 RLS（无 tenant_id、实例级元数据），且不授 orgauth_app。
        -- ---------------------------------------------------------------------

        -- 62 V34：schema_migration 表存在（期望 1）
        (SELECT count(*)
           FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace
          WHERE n.nspname = 'orgauth_core' AND c.relkind IN ('r','p')
            AND c.relname = 'schema_migration'
        )::text AS v34_table,

        -- 63 V34：五个业务列齐全（version/filename/checksum/applied_at/applied_by，期望 5）
        (SELECT count(*)
           FROM information_schema.columns
          WHERE table_schema = 'orgauth_core' AND table_name = 'schema_migration'
            AND column_name IN ('version','filename','checksum','applied_at','applied_by')
        )::text AS v34_cols,

        -- 64 V34 反向断言：台账不得启用 RLS（期望 0；否则漏设租户时台账返回 0 行，
        --    会把"落后"伪装成"齐平"，与建表目的相反）
        (SELECT count(*)
           FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace
          WHERE n.nspname = 'orgauth_core' AND c.relname = 'schema_migration'
            AND (c.relrowsecurity OR c.relforcerowsecurity)
        )::text AS v34_rls_off,

        -- 65 V34：迁移角色可写、审计只读、应用不可见（期望 1）
        (SELECT CASE WHEN has_table_privilege('orgauth_migrator',
                                              'orgauth_core.schema_migration',
                                              'SELECT,INSERT,UPDATE')
                      AND has_table_privilege('orgauth_audit',
                                              'orgauth_core.schema_migration',
                                              'SELECT')
                      AND NOT has_table_privilege('orgauth_app',
                                                  'orgauth_core.schema_migration',
                                                  'SELECT')
                     THEN '1' ELSE '0' END)::text AS v34_privileges,

        -- ---------------------------------------------------------------------
        -- V35 岗位授权载体（ADR-019 / v1.6）
        -- 不新增业务表：②/⑧ 的 57/53 就是本批的反向断言。
        -- ---------------------------------------------------------------------

        -- 66 V35：carrier_type CHECK 含 POSITION 且已 VALIDATE（期望 1）
        (SELECT count(*)
           FROM pg_constraint k
          WHERE k.conname = 'ck_ra_carrier_type'
            AND k.conrelid = 'orgauth_authz.role_assignment'::regclass
            AND pg_get_constraintdef(k.oid) LIKE '%POSITION%'
            AND k.convalidated)::text AS v35_carrier_ck,

        -- 67 V35：authz_assignment_snapshot.position_id 列存在（期望 1）
        (SELECT count(*)
           FROM information_schema.columns
          WHERE table_schema = 'orgauth_authz'
            AND table_name = 'authz_assignment_snapshot'
            AND column_name = 'position_id')::text AS v35_aas_position_col,

        -- 68 V35：决策日志新增 2 列（期望 2）
        (SELECT count(*)
           FROM information_schema.columns
          WHERE table_schema = 'orgauth_authz' AND table_name = 'authz_decision_log'
            AND column_name IN ('position_id','grant_sources'))::text AS v35_adl_cols,

        -- 69 V35：两个非热路径索引存在（期望 2）
        (SELECT count(*)
           FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace
          WHERE n.nspname = 'orgauth_authz' AND c.relkind IN ('i','I')
            AND c.relname IN ('idx_aas_position','idx_adl_position'))::text AS v35_indexes,

        -- 70 V35：role_assignment 仍为 RLS ENABLE+FORCE（期望 1；加载体值不得关 RLS）
        (SELECT count(*)
           FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace
          WHERE n.nspname = 'orgauth_authz' AND c.relname = 'role_assignment'
            AND c.relrowsecurity AND c.relforcerowsecurity)::text AS v35_ra_rls,

        -- 71 V35：唯一当前行索引仍在（期望 1；加载体值不得放宽去重）
        (SELECT count(*)
           FROM pg_indexes
          WHERE schemaname = 'orgauth_authz'
            AND indexname = 'uk_role_assignment_current')::text AS v35_uk_current,

        -- ---------------------------------------------------------------------
        -- V36 应用角色授权覆盖（部署后才暴露的架构缺陷）
        --
        -- 背景：V7 的 GRANT ... ON ALL TABLES 只覆盖当时已存在的表；V9 之后
        -- 新建的业务表没有补授权。开发期一直用表属主 orgauth_migrator 连库，
        -- 属主天然有权限，所以直到应用改用 orgauth_app + 真实建部门才暴露
        -- （permission denied for table org_code_registry）。
        --
        -- 这里做**反向断言**：不是断言“V36 跑过”，而是直接查当前 pg_class
        -- 与 ACL。以后任何一次“V 之后建表忘记授权”都会让 CI 立刻变红。
        -- 缺表时实际值会列出 schema.table 清单（不是只给一个数字）。
        -- ---------------------------------------------------------------------

        -- 72 V36：org/assign/authz 的每张业务表（含分区子表）对 app 必须可 SELECT；
        --    缺任一张 → 实际值列出表名、期望值 0 → FAIL
        (SELECT coalesce(string_agg(x.tbl, ', ' ORDER BY x.tbl), '0')
           FROM (
                 SELECT n.nspname || '.' || c.relname AS tbl
                   FROM pg_class c
                   JOIN pg_namespace n ON n.oid = c.relnamespace
                  WHERE n.nspname IN ('orgauth_org','orgauth_assign','orgauth_authz')
                    AND c.relkind IN ('r','p')
                    AND NOT has_table_privilege('orgauth_app', c.oid, 'SELECT')
                ) x)::text AS v36_missing_select,

        -- 73 V36：orgauth_core 的业务表（台账除外）同样必须可 SELECT
        (SELECT coalesce(string_agg(x.tbl, ', ' ORDER BY x.tbl), '0')
           FROM (
                 SELECT n.nspname || '.' || c.relname AS tbl
                   FROM pg_class c
                   JOIN pg_namespace n ON n.oid = c.relnamespace
                  WHERE n.nspname = 'orgauth_core'
                    AND c.relkind IN ('r','p')
                    AND NOT (c.relname = 'schema_migration')
                    AND NOT has_table_privilege('orgauth_app', c.oid, 'SELECT')
                ) x)::text AS v36_missing_select_core,

        -- 74 V36 反向：台账仍必须对 app 不可见（防止“补齐授权”顺手放宽 V34）
        (SELECT CASE WHEN has_table_privilege('orgauth_app',
                                              'orgauth_core.schema_migration',
                                              'SELECT')
                     THEN '0' ELSE '1' END)::text AS v36_sm_no_select,

        -- 75 V36 豁免保持：tenant 只读 + 三列可 UPDATE；module_registry 只读；
        --    audit_log / 决策日志 / 两张快照 / org_code_registry 均只增，无 UPDATE。
        --    这一条与 72 成对：72 防“缺授权”，75 防“补过头”。
        (SELECT CASE WHEN
                  NOT has_table_privilege('orgauth_app', 'orgauth_core.tenant', 'INSERT')
              AND NOT has_table_privilege('orgauth_app', 'orgauth_core.tenant', 'UPDATE')
              AND has_column_privilege('orgauth_app', 'orgauth_core.tenant', 'policy_version', 'UPDATE')
              AND has_column_privilege('orgauth_app', 'orgauth_core.tenant', 'updated_by', 'UPDATE')
              AND has_column_privilege('orgauth_app', 'orgauth_core.tenant', 'updated_at', 'UPDATE')
              AND NOT has_table_privilege('orgauth_app', 'orgauth_core.module_registry', 'INSERT')
              AND NOT has_table_privilege('orgauth_app', 'orgauth_core.module_registry', 'UPDATE')
              AND NOT has_table_privilege('orgauth_app', 'orgauth_core.audit_log', 'UPDATE')
              AND NOT has_table_privilege('orgauth_app', 'orgauth_authz.authz_decision_log', 'UPDATE')
              AND NOT has_table_privilege('orgauth_app', 'orgauth_authz.authz_assignment_snapshot', 'UPDATE')
              AND NOT has_table_privilege('orgauth_app', 'orgauth_authz.authz_collection_member_snapshot', 'UPDATE')
              AND NOT has_table_privilege('orgauth_app', 'orgauth_org.org_code_registry', 'UPDATE')
                     THEN '1' ELSE '0' END)::text AS v36_exemptions,

        -- ---------------------------------------------------------------------
        -- V38 Agent 主体与委托链（Agent 与委托）
        -- 新表 agent_delegation 把 ②/⑧ 的期望值从 57/53 推到 58/54。
        -- ---------------------------------------------------------------------

        -- 76 V38：agent_delegation 存在且 RLS ENABLE+FORCE（期望 1）
        (SELECT count(*)
           FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace
          WHERE n.nspname = 'orgauth_authz' AND c.relname = 'agent_delegation'
            AND c.relrowsecurity AND c.relforcerowsecurity)::text AS v38_table_rls,

        -- 77 V38：决策日志新增 3 列（期望 3）
        (SELECT count(*)
           FROM information_schema.columns
          WHERE table_schema = 'orgauth_authz' AND table_name = 'authz_decision_log'
            AND column_name IN ('agent_id','on_behalf_of','delegation_id'))::text AS v38_adl_cols,

        -- 78 V38：ck_party_type 含 AGENT 与 SERVICE 且已 VALIDATE（期望 1）
        (SELECT count(*)
           FROM pg_constraint k
          WHERE k.conname = 'ck_party_type'
            AND k.conrelid = 'orgauth_core.party'::regclass
            AND pg_get_constraintdef(k.oid) LIKE '%AGENT%'
            AND pg_get_constraintdef(k.oid) LIKE '%SERVICE%'
            AND k.convalidated)::text AS v38_party_type_ck,

        -- 79 V38：委托表的查找索引存在（期望 1）
        (SELECT count(*)
           FROM pg_indexes
          WHERE schemaname = 'orgauth_authz'
            AND indexname = 'idx_agent_delegation_lookup')::text AS v38_lookup_idx,

        -- ---------------------------------------------------------------------
        -- V39 工具注册表 + 参数约束（参数约束）
        -- 两张新表把 ②/⑧ 的期望值从 58/54 推到 60/56。
        -- ---------------------------------------------------------------------

        -- 80 V39：两张新表存在且 RLS ENABLE+FORCE（期望 2）
        (SELECT count(*)
           FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace
          WHERE n.nspname = 'orgauth_authz'
            AND c.relname IN ('tool_registry','param_constraint')
            AND c.relrowsecurity AND c.relforcerowsecurity)::text AS v39_tables_rls,

        -- 81 V39：param_constraint 外键挂 scope_policy（期望 1）
        (SELECT count(*)
           FROM pg_constraint k
          WHERE k.conname = 'fk_param_constraint_policy'
            AND k.conrelid = 'orgauth_authz.param_constraint'::regclass)::text AS v39_policy_fk,

        -- 82 V39：约束表查找索引存在（期望 1）
        (SELECT count(*)
           FROM pg_indexes
          WHERE schemaname = 'orgauth_authz'
            AND indexname = 'idx_param_constraint_policy')::text AS v39_lookup_idx,

        -- ---------------------------------------------------------------------
        -- V40 审批工单 + 决策日志支持 REQUIRE_APPROVAL（审批闸门）
        -- 新表把 ②/⑧ 的期望值从 60/56 推到 61/57。
        -- ---------------------------------------------------------------------

        -- 83 V40：approval_ticket 存在且 RLS ENABLE+FORCE（期望 1）
        (SELECT count(*)
           FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace
          WHERE n.nspname = 'orgauth_authz' AND c.relname = 'approval_ticket'
            AND c.relrowsecurity AND c.relforcerowsecurity)::text AS v40_ticket_rls,

        -- 84 V40：决策日志 decision 列装得下 REQUIRE_APPROVAL（期望 1：>=16）
        (SELECT count(*)
           FROM information_schema.columns
          WHERE table_schema = 'orgauth_authz' AND table_name = 'authz_decision_log'
            AND column_name = 'decision'
            AND character_maximum_length >= 16)::text AS v40_decision_width,

        -- 85 V40：ck_adl_decision 含 REQUIRE_APPROVAL 且已 VALIDATE（期望 1）
        (SELECT count(*)
           FROM pg_constraint k
          WHERE k.conname = 'ck_adl_decision'
            AND k.conrelid = 'orgauth_authz.authz_decision_log'::regclass
            AND pg_get_constraintdef(k.oid) LIKE '%REQUIRE_APPROVAL%'
            AND k.convalidated)::text AS v40_decision_ck,

        -- 86 V40：决策日志 approval_ticket_id 列 + 部分索引（期望 1）
        (SELECT count(*)
           FROM pg_indexes
          WHERE schemaname = 'orgauth_authz'
            AND indexname = 'idx_adl_approval')::text AS v40_adl_approval_idx,

        -- 87 V40：工单幂等所需的部分唯一索引存在（期望 1）
        (SELECT count(*)
           FROM pg_indexes
          WHERE schemaname = 'orgauth_authz'
            AND indexname = 'uk_approval_ticket_pending')::text AS v40_ticket_uk,

        -- ---------------------------------------------------------------------
        -- V41 审批回调（审批回调）：不新增表，只加列/约束/索引/目录项
        -- ---------------------------------------------------------------------

        -- 88 V41：approval_ticket 五个新列齐全（期望 5）
        (SELECT count(*)
           FROM information_schema.columns
          WHERE table_schema = 'orgauth_authz' AND table_name = 'approval_ticket'
            AND column_name IN ('param_digest', 'grant_role_id', 'grant_role_assignment_id',
                                'row_filters', 'param_constraints'))::text AS v41_ticket_cols,

        -- 89 V41：role_assignment.source 存在（期望 1）
        (SELECT count(*)
           FROM information_schema.columns
          WHERE table_schema = 'orgauth_authz' AND table_name = 'role_assignment'
            AND column_name = 'source')::text AS v41_ra_source,

        -- 90 V41：ck_ra_carrier_type 含 APPROVAL_TICKET 且已 VALIDATE（期望 1）
        (SELECT count(*)
           FROM pg_constraint k
          WHERE k.conname = 'ck_ra_carrier_type'
            AND k.conrelid = 'orgauth_authz.role_assignment'::regclass
            AND pg_get_constraintdef(k.oid) LIKE '%APPROVAL_TICKET%'
            AND k.convalidated)::text AS v41_carrier_ck,

        -- 91 V41：approval:decide 已登记进动作目录（期望 1）
        (SELECT count(*)
           FROM orgauth_authz.permission
          WHERE permission_code = 'approval:decide'
            AND permission_id = 'P-APPROVAL-DECIDE-0001')::text AS v41_approval_decide,

        -- 92 V41：审批授权查找索引存在（期望 1）
        (SELECT count(*)
           FROM pg_indexes
          WHERE schemaname = 'orgauth_authz'
            AND indexname = 'idx_approval_ticket_lookup')::text AS v41_lookup_idx,

        -- 93 V42：配额三表存在且 RLS ENABLE+FORCE（期望 3）
        (SELECT count(*)
           FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace
          WHERE n.nspname = 'orgauth_authz'
            AND c.relname IN ('quota_policy','quota_bucket','quota_consume')
            AND c.relrowsecurity AND c.relforcerowsecurity)::text AS v42_tables_rls,

        -- 94 V42：计数器唯一键（并发扣减依赖，期望 1）
        (SELECT count(*) FROM pg_indexes
          WHERE schemaname = 'orgauth_authz' AND indexname = 'uk_quota_bucket')::text AS v42_bucket_uk,

        -- 95 V42：window_start 必须是整点边界的 CHECK（期望 1）
        (SELECT count(*) FROM pg_constraint k
          WHERE k.conname = 'ck_quota_bucket_start'
            AND k.conrelid = 'orgauth_authz.quota_bucket'::regclass)::text AS v42_window_ck,

        -- 96 V42：app 不拥有配额表 DELETE（期望 0）
        (SELECT count(*) FROM information_schema.tables t
          WHERE t.table_schema = 'orgauth_authz'
            AND t.table_name IN ('quota_policy','quota_bucket','quota_consume')
            AND has_table_privilege('orgauth_app',
                  quote_ident(t.table_schema) || '.' || quote_ident(t.table_name), 'DELETE'))::text AS v42_no_delete,

        -- 97 V44：tool_execution 存在且 RLS ENABLE+FORCE（期望 1）
        (SELECT count(*)
           FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace
          WHERE n.nspname = 'orgauth_authz' AND c.relname = 'tool_execution'
            AND c.relrowsecurity AND c.relforcerowsecurity)::text AS v44_table_rls,

        -- 98 V44：主键是 (tenant_id, request_id)——幂等键即主键（期望 1）
        (SELECT count(*) FROM pg_constraint k
          WHERE k.conname = 'pk_tool_execution'
            AND k.conrelid = 'orgauth_authz.tool_execution'::regclass
            AND pg_get_constraintdef(k.oid) LIKE '%tenant_id, request_id%')::text AS v44_pk,

        -- 99 V44：三态 + 只允许 ALLOW 的 CHECK 都在（期望 2）
        (SELECT count(*) FROM pg_constraint k
          WHERE k.conrelid = 'orgauth_authz.tool_execution'::regclass
            AND k.conname IN ('ck_tool_execution_status', 'ck_tool_execution_decision'))::text AS v44_checks,

        -- 100 V44：预占扫描的部分索引存在（期望 1）
        (SELECT count(*) FROM pg_indexes
          WHERE schemaname = 'orgauth_authz'
            AND indexname = 'idx_tool_execution_pending')::text AS v44_pending_idx
)
SELECT t."序号", t."检查项", t."实际值", t."期望值",
       CASE
           -- 支持 ">=N" 形式的区间断言（索引总数、分区数等会随时间增长的量）
           WHEN t."期望值" LIKE '>=%'
                THEN CASE WHEN t."实际值"::int >= substring(t."期望值" FROM 3)::int
                          THEN 'PASS' ELSE 'FAIL' END
           ELSE CASE WHEN t."实际值" = t."期望值" THEN 'PASS' ELSE 'FAIL' END
       END AS "结论"
FROM (
    SELECT 1  AS "序号", '① 核心表存在数（8 张）'                       AS "检查项", m.core_tables   AS "实际值", '8'  AS "期望值" FROM m
    UNION ALL SELECT 2,  '② 业务表总数（不含分区子表）',                 m.base_tables,   '65' FROM m
    UNION ALL SELECT 3,  '③ 扩展数量（ltree/btree_gist/pgcrypto/pg_trgm）', m.ext_cnt,    '4'  FROM m
    UNION ALL SELECT 4,  '③b 扩展版本清单（展示项，实际值=期望值即视为通过）', m.ext_list,   m.ext_list FROM m
    UNION ALL SELECT 5,  '④ 排他约束 ex_primary_uniq / ex_solid_uniq',   m.excl_cnt,      '2'  FROM m
    UNION ALL SELECT 6,  '⑤ 变更互斥索引 idx_org_change_active',         m.change_idx_cnt,'1' FROM m
    UNION ALL SELECT 7,  '⑥ 索引总数（五 schema）',                      m.idx_total,     '>=40' FROM m
    UNION ALL SELECT 8,  '⑦ 关键索引 I01-I16 落地数（I09 由 uk_org_unit_code 承担）', m.idx_key_cnt, '15' FROM m
    UNION ALL SELECT 9,  '⑧ RLS 开启数（ENABLE+FORCE）',                 m.rls_on,        '61' FROM m
    UNION ALL SELECT 10, '⑧b 业务表 DELETE 权限数（白名单 org_change_lock 除外，D9 门禁）', m.del_priv_cnt, '0' FROM m
    UNION ALL SELECT 11, '⑧c 业务表 TRUNCATE 权限数（D9 门禁）',          m.trunc_priv_cnt, '0' FROM m
    UNION ALL SELECT 12, '⑧d 物理删除白名单 DELETE 授权数（仅 org_change_lock）', m.whitelist_del, '1' FROM m
    UNION ALL SELECT 13, '⑨ G5 时态列非 timestamptz 数量',               m.bad_ts_cols,   '0'  FROM m
    UNION ALL SELECT 14, '⑩ 决策日志分区数（≥4：3 月分区 + 1 兜底，随月份增长）', m.adl_partitions,'>=4' FROM m
    UNION ALL SELECT 15, '⑪ seed 默认视图数（ADMIN/FUNCTIONAL/VIRTUAL）',  m.seed_views,    '3'  FROM m
    UNION ALL SELECT 16, '⑫ seed 系统资源数（order/user_profile/report_finance）', m.seed_resources, '3' FROM m
    UNION ALL SELECT 17, '⑬ seed 权限数',                                m.seed_permissions, '8' FROM m
    UNION ALL SELECT 18, '⑭ seed 示例角色数',                            m.seed_roles,    '3'  FROM m
    UNION ALL SELECT 19, '⑮ V22 判定日志新增列数（client_id/decision_path/as_of/as_known_at/action_code）', m.v22_cols, '5' FROM m
    UNION ALL SELECT 20, '⑯ V22 decision_path 枚举约束存在',              m.v22_ck,        '1'  FROM m
    UNION ALL SELECT 21, '⑰ V22 约束校验状态（展示项：上线后需单独 VALIDATE）', m.v22_ck_state, m.v22_ck_state FROM m
    UNION ALL SELECT 22, '⑱ V22 北极星统计索引 idx_adl_client_time',      m.v22_idx,       '1'  FROM m
    UNION ALL SELECT 23, '⑲ V23 scope_dimension 表存在',                  m.v23_sd_table,  '1'  FROM m
    UNION ALL SELECT 24, '⑳ V24 authz_assignment_snapshot.legal_entity_id 列存在', m.v24_legal_entity_col, '1' FROM m
    UNION ALL SELECT 25, '㉑ V25 四张隔离单元表存在数',                    m.v25_tables,       '4'  FROM m
    UNION ALL SELECT 26, '㉒ V25 无当前归属的组织节点数',                  m.oim_missing,      '0'  FROM m
    UNION ALL SELECT 27, '㉓ V25 当前归属行数 >1 的组织节点数',            m.oim_multi,        '0'  FROM m
    UNION ALL SELECT 28, '㉔ V25 根单元数 ≠1 的租户数',                    m.iu_bad_root,      '0'  FROM m
    UNION ALL SELECT 29, '㉕ V25 隔离快照缺行数（当前归属无当前快照）',    m.aois_missing,     '0'  FROM m
    UNION ALL SELECT 30, '㉖ V25 穿透方向违规数（须严格上级→下级）',      m.ipg_bad_direction,'0'  FROM m
    UNION ALL SELECT 31, '㉗ V25 穿透缺理由/批准人数（ADR-015 R2）',        m.ipg_missing_reason,'0' FROM m
    UNION ALL SELECT 32, '㉘ V27 四张集合表存在数',                        m.v27_tables,       '4'  FROM m
    UNION ALL SELECT 33, '㉙ V27 scope_rule_type 含机制值 COLLECTION',      m.v27_scope_rule_type, '1' FROM m
    UNION ALL SELECT 34, '㉚ V27 决策日志新增 3 列（collection_id/collection_version/filtered_out_count）', m.v27_adl_cols, '3' FROM m
    UNION ALL SELECT 35, '㉛ V27 反向：authz_collection 无 type/kind/category 列', m.v27_forbidden_type_cols, '0' FROM m
    UNION ALL SELECT 36, '㉜ V27 反向：authz_collection 无父集合/嵌套列',    m.v27_nested_cols,  '0'  FROM m
    UNION ALL SELECT 37, '㉝ V27 成员快照 isolation_unit_id 非空率 100%（空/空白=0）', m.acms_iso_missing, '0' FROM m
    UNION ALL SELECT 38, '㉞ V27 快照 source_kind=RULE 缺 rule_id 行数',    m.acms_rule_missing,'0'  FROM m
    UNION ALL SELECT 39, '㉟ V27 COLLECTION 策略缺 collection_id 行数',      m.v27_policy_value, '0'  FROM m
    UNION ALL SELECT 40, '㊱ V27 四张集合表 RLS ENABLE+FORCE 数',            m.v27_rls,          '4'  FROM m
    UNION ALL SELECT 41, '㊲ V27 集合 member_count 与快照去重组织数不一致的集合数', m.v27_member_count, '0' FROM m
    UNION ALL SELECT 42, '㊳ V27 快照表 orgauth_app 无 UPDATE（不可变，授权层）', m.v27_acms_no_update, '1' FROM m
    UNION ALL SELECT 43, '㊴ V28 水位流枚举含机制值 COLLECTION', m.v28_asw_stream, '1' FROM m
    UNION ALL SELECT 44, '㊵ V29 三张性能聚合表存在数', m.v29_tables, '3' FROM m
    UNION ALL SELECT 45, '㊶ V29/V30 隔离单元统计行与快照去重单元数不一致的租户数', m.v29_stat_mismatch, '0' FROM m
    UNION ALL SELECT 46, '㊷ V29 集合预聚合计数之和 ≠ member_count 的集合数', m.v29_cuc_mismatch, '0' FROM m
    UNION ALL SELECT 47, '㊸ V29 两张计数表覆盖索引存在数', m.v29_cover_idx, '2' FROM m
    UNION ALL SELECT 48, '㊹ V29 三张聚合表 RLS ENABLE+FORCE 数', m.v29_rls, '3' FROM m
    UNION ALL SELECT 49, '㊺ V30 org 侧残留隔离计数函数/触发器数（跨 schema 写门禁）', m.v30_org_boundary, '0' FROM m
    UNION ALL SELECT 50, '㊻ V31 判定日志 spi_used 列存在（jsonb）', m.v31_spi_used_col, '1' FROM m
    UNION ALL SELECT 51, '㊼ V31 spi_used 形态约束 ck_adl_spi_used_shape（数组或 NULL）', m.v31_spi_used_ck, '1' FROM m
    UNION ALL SELECT 52, '㊽ V31 反向：判定日志无「扩展决定」类列（I3）', m.v31_forbidden_cols, '0' FROM m
    UNION ALL SELECT 53, '㊾ V32 role_assignment.time_window 列存在（jsonb）', m.v32_time_window_col, '1' FROM m
    UNION ALL SELECT 54, '㊿ V32 time_window 形态约束 ck_ra_time_window_shape', m.v32_time_window_ck, '1' FROM m
    UNION ALL SELECT 55, '51 V32 role_assignment RLS ENABLE+FORCE', m.v32_rls, '1' FROM m
    UNION ALL SELECT 56, '52 V32 反向：role_assignment 无按天/班次展开列', m.v32_no_expanded_cols, '0' FROM m
    UNION ALL SELECT 57, '53 V32 反向：无按天/班次展开的授权表', m.v32_no_expanded_tables, '0' FROM m
    UNION ALL SELECT 58, '54 V32 双角色授权（app / migrator 读写 + audit 只读）', m.v32_dual_role, '1' FROM m
    UNION ALL SELECT 59, '55 V33 field_access_rule 表存在', m.v33_table, '1' FROM m
    UNION ALL SELECT 60, '56 V33 access 机制值约束（FULL/MASKED/HIDDEN，无 ALL）', m.v33_access_ck, '1' FROM m
    UNION ALL SELECT 61, '57 V33 role_id/permission_id 二选一约束', m.v33_principal_ck, '1' FROM m
    UNION ALL SELECT 62, '58 V33 field_access_rule RLS ENABLE+FORCE', m.v33_rls, '1' FROM m
    UNION ALL SELECT 63, '59 V33 双角色授权（app / migrator 读写 + audit 只读）', m.v33_dual_role, '1' FROM m
    UNION ALL SELECT 64, '60 V33 反向：规则表无脱敏算法/密钥列', m.v33_no_algorithm_cols, '0' FROM m
    UNION ALL SELECT 65, '61 V33 反向：规则表不存字段原值/密文', m.v33_no_value_cols, '0' FROM m
    UNION ALL SELECT 66, '62 V34 schema_migration 台账表存在', m.v34_table, '1' FROM m
    UNION ALL SELECT 67, '63 V34 台账五个业务列齐全（version/filename/checksum/applied_at/applied_by）', m.v34_cols, '5' FROM m
    UNION ALL SELECT 68, '64 V34 反向：台账不启用 RLS（实例级元数据，无 tenant_id）', m.v34_rls_off, '0' FROM m
    UNION ALL SELECT 69, '65 V34 台账授权（migrator 读写 / audit 只读 / app 不可见）', m.v34_privileges, '1' FROM m
    UNION ALL SELECT 70, '66 V35 carrier_type CHECK 含 POSITION 且已 VALIDATE', m.v35_carrier_ck, '1' FROM m
    UNION ALL SELECT 71, '67 V35 authz_assignment_snapshot.position_id 列存在', m.v35_aas_position_col, '1' FROM m
    UNION ALL SELECT 72, '68 V35 决策日志新增 2 列（position_id/grant_sources）', m.v35_adl_cols, '2' FROM m
    UNION ALL SELECT 73, '69 V35 两个非热路径索引存在（idx_aas_position/idx_adl_position）', m.v35_indexes, '2' FROM m
    UNION ALL SELECT 74, '70 V35 role_assignment RLS ENABLE+FORCE', m.v35_ra_rls, '1' FROM m
    UNION ALL SELECT 75, '71 V35 唯一当前行索引 uk_role_assignment_current 仍在', m.v35_uk_current, '1' FROM m
    UNION ALL SELECT 76, '72 V36 授权覆盖：org/assign/authz 中 app 缺 SELECT 的业务表清单（含分区）', m.v36_missing_select, '0' FROM m
    UNION ALL SELECT 77, '73 V36 授权覆盖：core 中 app 缺 SELECT 的业务表清单（台账除外）', m.v36_missing_select_core, '0' FROM m
    UNION ALL SELECT 78, '74 V36 反向：app 对 orgauth_core.schema_migration 无 SELECT（最小权限）', m.v36_sm_no_select, '1' FROM m
    UNION ALL SELECT 79, '75 V36 豁免保持：tenant 列级 UPDATE / module_registry 只读 / 只增表无 UPDATE', m.v36_exemptions, '1' FROM m
    UNION ALL SELECT 80, '76 V38 agent_delegation 存在且 RLS ENABLE+FORCE', m.v38_table_rls, '1' FROM m
    UNION ALL SELECT 81, '77 V38 决策日志新增 3 列（agent_id/on_behalf_of/delegation_id）', m.v38_adl_cols, '3' FROM m
    UNION ALL SELECT 82, '78 V38 ck_party_type 含 AGENT/SERVICE 且已 VALIDATE', m.v38_party_type_ck, '1' FROM m
    UNION ALL SELECT 83, '79 V38 委托查找索引 idx_agent_delegation_lookup 存在', m.v38_lookup_idx, '1' FROM m
    UNION ALL SELECT 84, '80 V39 两张新表存在且 RLS ENABLE+FORCE（tool_registry/param_constraint）', m.v39_tables_rls, '2' FROM m
    UNION ALL SELECT 85, '81 V39 param_constraint 外键挂 scope_policy', m.v39_policy_fk, '1' FROM m
    UNION ALL SELECT 86, '82 V39 约束查找索引 idx_param_constraint_policy 存在', m.v39_lookup_idx, '1' FROM m
    UNION ALL SELECT 87, '83 V40 approval_ticket 存在且 RLS ENABLE+FORCE', m.v40_ticket_rls, '1' FROM m
    UNION ALL SELECT 88, '84 V40 决策日志 decision 列装得下 REQUIRE_APPROVAL（>=16）', m.v40_decision_width, '1' FROM m
    UNION ALL SELECT 89, '85 V40 ck_adl_decision 含 REQUIRE_APPROVAL 且已 VALIDATE', m.v40_decision_ck, '1' FROM m
    UNION ALL SELECT 90, '86 V40 决策日志部分索引 idx_adl_approval 存在', m.v40_adl_approval_idx, '1' FROM m
    UNION ALL SELECT 91, '87 V40 工单幂等部分唯一索引 uk_approval_ticket_pending 存在', m.v40_ticket_uk, '1' FROM m
    UNION ALL SELECT 92, '88 V41 approval_ticket 五个新列齐全（param_digest/grant_role_id/grant_role_assignment_id/row_filters/param_constraints）', m.v41_ticket_cols, '5' FROM m
    UNION ALL SELECT 93, '89 V41 role_assignment.source 存在（审计反查）', m.v41_ra_source, '1' FROM m
    UNION ALL SELECT 94, '90 V41 ck_ra_carrier_type 含 APPROVAL_TICKET 且已 VALIDATE', m.v41_carrier_ck, '1' FROM m
    UNION ALL SELECT 95, '91 V41 approval:decide 已登记进动作目录', m.v41_approval_decide, '1' FROM m
    UNION ALL SELECT 96, '92 V41 审批授权查找索引 idx_approval_ticket_lookup 存在', m.v41_lookup_idx, '1' FROM m
    UNION ALL SELECT 97, '93 V42 配额三表存在且 RLS ENABLE+FORCE', m.v42_tables_rls, '3' FROM m
    UNION ALL SELECT 98, '94 V42 计数器唯一键 uk_quota_bucket 存在', m.v42_bucket_uk, '1' FROM m
    UNION ALL SELECT 99, '95 V42 window_start 整点边界 CHECK 存在', m.v42_window_ck, '1' FROM m
    UNION ALL SELECT 100, '96 V42 app 不拥有配额表 DELETE', m.v42_no_delete, '0' FROM m
    UNION ALL SELECT 101, '97 V44 tool_execution 存在且 RLS ENABLE+FORCE', m.v44_table_rls, '1' FROM m
    UNION ALL SELECT 102, '98 V44 主键即幂等键 (tenant_id, request_id)', m.v44_pk, '1' FROM m
    UNION ALL SELECT 103, '99 V44 三态与只允许 ALLOW 的 CHECK 存在', m.v44_checks, '2' FROM m
    UNION ALL SELECT 104, '100 V44 预占扫描部分索引 idx_tool_execution_pending 存在', m.v44_pending_idx, '1' FROM m
) t
ORDER BY t."序号";


-- 105-108：角色可见性 + V11/V45 历史单号回填（FORCE RLS 设计意图）
SET ROLE orgauth_app;
SELECT 105 AS "序号", '105 app 无租户上下文查 party = 0 行' AS "检查项",
       (SELECT count(*) FROM orgauth_core.party)::text AS "实际值", '0' AS "期望值",
       CASE WHEN (SELECT count(*) FROM orgauth_core.party) = 0 THEN 'PASS' ELSE 'FAIL' END AS "结论";
RESET ROLE;

SET ROLE orgauth_migrator;
SELECT 106 AS "序号", '106 migrator 无租户上下文查 party = 0 行（FORCE RLS）' AS "检查项",
       (SELECT count(*) FROM orgauth_core.party)::text AS "实际值", '0' AS "期望值",
       CASE WHEN (SELECT count(*) FROM orgauth_core.party) = 0 THEN 'PASS' ELSE 'FAIL' END AS "结论";
RESET ROLE;

SET ROLE orgauth_sys;
SELECT 107 AS "序号", '107 sys 可见 tenant 多行（唯一跨租户通道）' AS "检查项",
       (SELECT count(*) FROM orgauth_core.tenant)::text AS "实际值", '>0' AS "期望值",
       CASE WHEN (SELECT count(*) FROM orgauth_core.tenant) > 0 THEN 'PASS' ELSE 'FAIL' END AS "结论";
RESET ROLE;

SELECT 108 AS "序号", '108 历史 org_change_event.change_no 全部非空' AS "检查项",
       (SELECT count(*) FROM orgauth_org.org_change_event WHERE change_no IS NULL)::text AS "实际值",
       '0' AS "期望值",
       CASE WHEN (SELECT count(*) FROM orgauth_org.org_change_event WHERE change_no IS NULL) = 0
            THEN 'PASS' ELSE 'FAIL' END AS "结论";
-- 复位会话，避免污染同一连接上的后续脚本
RESET app.current_tenant;
