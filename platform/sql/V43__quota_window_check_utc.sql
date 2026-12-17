-- =============================================================================
-- V43 · 修正 V42 的 ck_quota_bucket_start：改为与时区无关
--
-- 问题：V42 写成
--     window_start = date_trunc('day', window_start)
--   date_trunc 对 timestamptz 使用**会话时区**。JDBC 会话是 UTC 时插入通过，
--   而 psql（Asia/Shanghai，+08）更新同一行时，date_trunc 得到 16:00Z，与存储值不等，
--   于是**任何非 UTC 会话下的 UPDATE 都会被判违约** —— 这会卡住运维改额度（§5.4.9）
--   以及一切非 UTC 连接池的扣减。
--
-- 修法：先把时间戳转成"UTC 墙上时间"（timestamp without time zone），
--   再与该墙上时间按日/月截断的结果比较——此时不再依赖会话时区。
--
-- ⚠️ 可移植性：此约束使用 `AT TIME ZONE` 归一化，属 **PostgreSQL 特有**语法。
--   若将来支持 MySQL/Oracle，需改写为等价表达式（如 `CONVERT_TZ`）或移到应用层校验，
--   否则迁移不可移植。
-- =============================================================================

SET search_path = orgauth_authz, public;
SET lock_timeout = '3s';

ALTER TABLE orgauth_authz.quota_bucket DROP CONSTRAINT IF EXISTS ck_quota_bucket_start;

ALTER TABLE orgauth_authz.quota_bucket
    ADD CONSTRAINT ck_quota_bucket_start CHECK (
        (window_kind = 'DAY'
         AND (window_start AT TIME ZONE 'UTC')
             = date_trunc('day', window_start AT TIME ZONE 'UTC'))
        OR
        (window_kind = 'MONTH'
         AND (window_start AT TIME ZONE 'UTC')
             = date_trunc('month', window_start AT TIME ZONE 'UTC'))
    ) NOT VALID;

ALTER TABLE orgauth_authz.quota_bucket VALIDATE CONSTRAINT ck_quota_bucket_start;

RESET lock_timeout;

COMMENT ON CONSTRAINT ck_quota_bucket_start ON orgauth_authz.quota_bucket
    IS '配额：window_start 必须是 UTC 日/月整点边界。用 AT TIME ZONE ''UTC'' 归一化，'
       '避免 date_trunc 依赖会话时区（V43 修正 V42 的时区依赖缺陷）';

DO $do$
DECLARE v_def text;
BEGIN
    SELECT pg_get_constraintdef(oid) INTO v_def
      FROM pg_constraint
     WHERE conname = 'ck_quota_bucket_start'
       AND conrelid = 'orgauth_authz.quota_bucket'::regclass;
    IF v_def IS NULL THEN
        RAISE EXCEPTION 'V43 自检失败：ck_quota_bucket_start 不存在';
    END IF;
    -- PostgreSQL 会把 AT TIME ZONE 'UTC' 规范化成 timezone('UTC', col)，两种写法都要认
    IF v_def NOT LIKE '%AT TIME ZONE%' AND v_def NOT LIKE '%timezone(%' THEN
        RAISE EXCEPTION 'V43 自检失败：约束未做 UTC 归一化（仍是会话时区相关）：%', v_def;
    END IF;
END
$do$;
