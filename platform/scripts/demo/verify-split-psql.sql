-- =============================================================================
-- 拆部门（SPLIT）验证：直接用 SQL 取证据，绕开 API 契约试错
-- 用法：sudo -u postgres psql -d orgauth -f verify-split-psql.sql
-- =============================================================================

\echo '== 1) 变更类型枚举是否齐全（期望 6 种）'
SELECT DISTINCT change_type FROM orgauth_org.org_change_event WHERE tenant_id = 'T-DEMO' ORDER BY 1;

\echo '== 2) 约束定义：change_type 允许哪些值'
SELECT pg_get_constraintdef(oid) FROM pg_constraint WHERE conname = 'ck_oce_change_type';

\echo '== 3) 待拆部门（电厂A）现在的区间：执行前应为 valid_to = infinity'
SELECT org_unit_id, org_name, lifecycle_status, valid_from, valid_to
  FROM orgauth_org.org_unit
 WHERE tenant_id = 'T-DEMO' AND org_unit_id = 'OU-PLANTA';

\echo '== 4) 电厂A 下有多少在岗任职（决定 affected_people 是否非零）'
SELECT count(*) AS active_assignments
  FROM orgauth_assign.assignment
 WHERE tenant_id = 'T-DEMO'
   AND org_unit_id = 'OU-PLANTA'
   AND valid_from <= now() AND valid_to > now();

\echo '== 5) 指向电厂A 的范围策略（拆完会成为孤儿策略）'
SELECT policy_id, scope_rule_type, scope_rule_value, is_active
  FROM orgauth_authz.scope_policy
 WHERE tenant_id = 'T-DEMO' AND scope_rule_value::text LIKE '%OU-PLANTA%';

\echo '== 6) 现有变更单（看状态机：待确认 / 执行中 / 已生效）'
SELECT change_id, change_type, status, effect_date, created_at
  FROM orgauth_org.org_change_event
 WHERE tenant_id = 'T-DEMO'
 ORDER BY created_at DESC
 LIMIT 10;

\echo '== 7) 回滚单是否指向原变更（parent_change_id）'
SELECT change_id, change_type, parent_change_id, status
  FROM orgauth_org.org_change_event
 WHERE tenant_id = 'T-DEMO' AND change_type = 'ROLLBACK';
