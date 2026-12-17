-- =============================================================================
-- V28 · authz_snapshot_watermark.stream 枚举扩 COLLECTION
--
-- 背景：V27（ADR-016）新增集合型授权对象，判定侧需要记录「集合成员快照」的
--       消费水位；而 V15 建表时 ck_asw_stream 只允许 ASSIGNMENT / ORG_PATH，
--       写入 COLLECTION 水位会被 23514 拒绝。
--
-- 本文件只做「只增不改」：
--   · 仅重建 orgauth_authz.authz_snapshot_watermark 的 CHECK 约束，
--     把机制值 COLLECTION 加入白名单；
--   · 不改 V15 文件内容，不改表结构、不改数据、不新增表/列/索引；
--   · 不加任何业务分类值（ADR-014 R4 / ADR-016 D1），只加一个流枚举。
--
-- 幂等：先读 pg_get_constraintdef；已含 COLLECTION 则跳过，避免每次重跑都持锁。
--       带 lock_timeout（与 V24/V25/V27 同口径），锁等待超时即失败而非无限挂起。
--
-- 执行顺序：V15 已建表并建约束；本文件由 run-all.ps1 排在 V27 之后。
-- =============================================================================

SET search_path = orgauth_authz, public;

SET lock_timeout = '3s';
DO $do$
DECLARE
    v_def text;
BEGIN
    SELECT pg_get_constraintdef(k.oid) INTO v_def
      FROM pg_constraint k
     WHERE k.conname = 'ck_asw_stream'
       AND k.conrelid = 'orgauth_authz.authz_snapshot_watermark'::regclass;

    IF v_def IS NULL THEN
        -- 兼容「表存在但约束缺失」的中间态：直接补一条完整的枚举约束
        ALTER TABLE orgauth_authz.authz_snapshot_watermark
            ADD CONSTRAINT ck_asw_stream
            CHECK (stream IN ('ASSIGNMENT', 'ORG_PATH', 'COLLECTION'));
    ELSIF v_def NOT LIKE '%COLLECTION%' THEN
        ALTER TABLE orgauth_authz.authz_snapshot_watermark
            DROP CONSTRAINT ck_asw_stream;
        ALTER TABLE orgauth_authz.authz_snapshot_watermark
            ADD CONSTRAINT ck_asw_stream
            CHECK (stream IN ('ASSIGNMENT', 'ORG_PATH', 'COLLECTION'));
    END IF;
END
$do$;
RESET lock_timeout;

COMMENT ON COLUMN orgauth_authz.authz_snapshot_watermark.stream
    IS '快照消费流：ASSIGNMENT-任职快照 / ORG_PATH-组织路径快照 / COLLECTION-集合成员快照（V28，ADR-016）；只允许机制值，不加业务分类';
