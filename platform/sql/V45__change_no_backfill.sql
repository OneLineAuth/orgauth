-- V45 · FORCE RLS 下的历史数据回填修复（V11 后续）
--
-- V11 的 UPDATE 在 migrator（非 BYPASSRLS）下命中 0 行且不报错；
-- 这里补授权并重跑回填，确保已有库与新库都能把历史 change_no 补齐。


SET ROLE orgauth_sys;
UPDATE orgauth_org.org_change_event
   SET change_no = 'CHG-' || to_char(effect_date, 'YYYYMMDD') || '-'
                   || right(change_id, 6)
 WHERE change_no IS NULL;
RESET ROLE;
