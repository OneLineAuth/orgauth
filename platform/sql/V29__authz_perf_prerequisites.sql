-- =============================================================================
-- V29 · 性能基线 P0 的判定前置聚合（2026-11-16，依据 性能基线_v1.0 §4.2/§4.4）
--
-- 目的（只增不改，不改变任何判定语义）：
--   P0-1  orgauth_authz.isolation_unit_stat：租户级「当前隔离单元数」预计算。
--         /check 只做主键点查一行，彻底移除每请求 1 万行 COUNT(DISTINCT)。
--         写入方 = orgauth_authz 内的快照同步触发器（本 schema 闭环）；
--         判定侧只读，严禁每请求更新本表；查不到按 0（收紧）。
--   P0-2  orgauth_authz.collection_unit_count / collection_view_unit_count：
--         集合物化时同步生成「按隔离单元」与「按视图×隔离单元」的成员计数。
--         判定只按可见单元 SUM 1–2 行，不再扫描 authz_collection_member_snapshot。
--
-- 本文件新增 3 张表 + 1 组 authz 内触发器/函数；初始回填在 V30：
--   ① orgauth_authz.isolation_unit_stat
--   ② orgauth_authz.collection_unit_count
--   ③ orgauth_authz.collection_view_unit_count
--
-- 【跨 schema 边界 · ADR-013 F1/R10】
--   · V29 起**不存在** org → authz 的跨 schema 写：旧版曾在
--     orgauth_org.isolation_unit 上建触发器写 authz 表，已判定违反 ADR-013 F1
--     （业务域之间零写）并删除；清理语句集中在 V30（DROP TRIGGER/FUNCTION IF EXISTS）。
--   · isolation_unit_stat 的唯一维护点在本文件 ①b：orgauth_authz 的
--     authz_org_isolation_snapshot 同步语句结束后，按受影响租户重算并幂等 upsert。
--   · 三张新表与既有表一样不建任何跨 schema 物理外键（tenant / org / collection
--     一律逻辑引用），租户边界由 FORCE RLS + 写入侧保证。
--   · collection_view_unit_count 的 view_id 是逻辑引用 → orgauth_org.org_view_definition；
--     物化时只读 authz 快照 authz_org_path_snapshot，不回源 org schema。
--
-- 幂等：IF NOT EXISTS / CREATE OR REPLACE FUNCTION / DROP TRIGGER IF EXISTS /
--       DO 块判约束 / ON CONFLICT。重复执行不报错、不改既有数据的语义。
-- 授权：orgauth_app 与 orgauth_migrator 各一份（TD-006）；不授 DELETE / TRUNCATE。
-- =============================================================================

SET search_path = orgauth_authz, public;

-- -----------------------------------------------------------------------------
-- ① P0-1：租户级隔离单元计数（判定侧主键点查一行）
--    unit_count = 该租户当前快照（transaction_to='infinity' 且 ACTIVE）中
--    COUNT(DISTINCT isolation_unit_id)。与判定侧 selectCurrentIsolationUnit 同口径；
--    0（无统计行）由判定侧按 0 处理（收紧，不回退全表 count）。
--    本表不是缓存：唯一写入方是 authz 内的快照同步触发器与 V30 一次性回填。
-- -----------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS orgauth_authz.isolation_unit_stat (
    tenant_id  VARCHAR(32) NOT NULL,
    unit_count INT         NOT NULL DEFAULT 0,
    updated_at TIMESTAMPTZ NOT NULL DEFAULT now(),

    CONSTRAINT pk_ius PRIMARY KEY (tenant_id),
    CONSTRAINT ck_ius_non_negative CHECK (unit_count >= 0)
);

-- 兼容「表已存在但约束缺失」的中间态（与 V25/V27 同口径）
DO $do$
BEGIN
    IF NOT EXISTS (SELECT 1 FROM pg_constraint
                    WHERE conname = 'ck_ius_non_negative'
                      AND conrelid = 'orgauth_authz.isolation_unit_stat'::regclass) THEN
        ALTER TABLE orgauth_authz.isolation_unit_stat
            ADD CONSTRAINT ck_ius_non_negative CHECK (unit_count >= 0);
    END IF;
END
$do$;

-- -----------------------------------------------------------------------------
-- ①b authz 内维护：快照同步语句结束后重算受影响租户的 unit_count
--     · 触发点 = orgauth_authz.authz_org_isolation_snapshot（组织/隔离归属快照
--       同步链路的写入表），同步完成后在 authz 本 schema 内重算；
--     · 语句级 + 转换表：一批同步只按租户重算一次，避免逐行 N 次 count；
--     · SECURITY DEFINER + 临时设置 app.current_tenant：FORCE RLS 下也能读写；
--     · 不读、不写、不建任何 orgauth_org 对象（ADR-013 F1：业务域之间零写）。
-- -----------------------------------------------------------------------------
CREATE OR REPLACE FUNCTION orgauth_authz.fn_refresh_isolation_unit_stat(p_tenant VARCHAR)
RETURNS void
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = orgauth_authz, pg_temp
AS $fn$
DECLARE
    v_prev  text;
    v_count integer;
BEGIN
    IF p_tenant IS NULL OR btrim(p_tenant) = '' THEN
        RETURN;
    END IF;

    v_prev := current_setting('app.current_tenant', true);
    PERFORM set_config('app.current_tenant', p_tenant, true);

    SELECT count(DISTINCT s.isolation_unit_id) INTO v_count
      FROM orgauth_authz.authz_org_isolation_snapshot s
     WHERE s.tenant_id = p_tenant
       AND s.transaction_to = 'infinity'::timestamptz
       AND s.record_status = 'ACTIVE';

    INSERT INTO orgauth_authz.isolation_unit_stat (tenant_id, unit_count, updated_at)
    VALUES (p_tenant, v_count, now())
    ON CONFLICT (tenant_id) DO UPDATE
        SET unit_count = EXCLUDED.unit_count,
            updated_at = now();

    IF v_prev IS NULL OR btrim(v_prev) = '' THEN
        PERFORM set_config('app.current_tenant', '', true);
    ELSE
        PERFORM set_config('app.current_tenant', v_prev, true);
    END IF;
END
$fn$;

-- 语句级转换表触发器：一个同步语句只重算一次。
-- PostgreSQL 的转换表只允许“单事件”触发器，因此 INSERT / UPDATE / DELETE 分开建；
-- UPDATE 同时带 OLD/NEW 转换表，覆盖 tenant_id 变更（旧租户也要重算）。
DROP TRIGGER IF EXISTS tg_aaois_unit_stat_iu ON orgauth_authz.authz_org_isolation_snapshot;
DROP FUNCTION IF EXISTS orgauth_authz.fn_aaois_stat_after_upsert();

CREATE OR REPLACE FUNCTION orgauth_authz.fn_aaois_stat_after_insert()
RETURNS trigger
LANGUAGE plpgsql
AS $fn$
DECLARE
    r_tenant record;
BEGIN
    FOR r_tenant IN SELECT DISTINCT tenant_id FROM new_rows LOOP
        PERFORM orgauth_authz.fn_refresh_isolation_unit_stat(r_tenant.tenant_id);
    END LOOP;
    RETURN NULL;
END
$fn$;

CREATE OR REPLACE FUNCTION orgauth_authz.fn_aaois_stat_after_update()
RETURNS trigger
LANGUAGE plpgsql
AS $fn$
DECLARE
    r_tenant record;
BEGIN
    FOR r_tenant IN
        SELECT DISTINCT tenant_id FROM (
            SELECT tenant_id FROM old_rows
            UNION
            SELECT tenant_id FROM new_rows
        ) changed
    LOOP
        PERFORM orgauth_authz.fn_refresh_isolation_unit_stat(r_tenant.tenant_id);
    END LOOP;
    RETURN NULL;
END
$fn$;

CREATE OR REPLACE FUNCTION orgauth_authz.fn_aaois_stat_after_delete()
RETURNS trigger
LANGUAGE plpgsql
AS $fn$
DECLARE
    r_tenant record;
BEGIN
    FOR r_tenant IN SELECT DISTINCT tenant_id FROM old_rows LOOP
        PERFORM orgauth_authz.fn_refresh_isolation_unit_stat(r_tenant.tenant_id);
    END LOOP;
    RETURN NULL;
END
$fn$;

DROP TRIGGER IF EXISTS tg_aaois_unit_stat_ins ON orgauth_authz.authz_org_isolation_snapshot;
CREATE TRIGGER tg_aaois_unit_stat_ins
    AFTER INSERT ON orgauth_authz.authz_org_isolation_snapshot
    REFERENCING NEW TABLE AS new_rows
    FOR EACH STATEMENT
    EXECUTE FUNCTION orgauth_authz.fn_aaois_stat_after_insert();

DROP TRIGGER IF EXISTS tg_aaois_unit_stat_upd ON orgauth_authz.authz_org_isolation_snapshot;
CREATE TRIGGER tg_aaois_unit_stat_upd
    AFTER UPDATE ON orgauth_authz.authz_org_isolation_snapshot
    REFERENCING OLD TABLE AS old_rows NEW TABLE AS new_rows
    FOR EACH STATEMENT
    EXECUTE FUNCTION orgauth_authz.fn_aaois_stat_after_update();

DROP TRIGGER IF EXISTS tg_aaois_unit_stat_del ON orgauth_authz.authz_org_isolation_snapshot;
CREATE TRIGGER tg_aaois_unit_stat_del
    AFTER DELETE ON orgauth_authz.authz_org_isolation_snapshot
    REFERENCING OLD TABLE AS old_rows
    FOR EACH STATEMENT
    EXECUTE FUNCTION orgauth_authz.fn_aaois_stat_after_delete();

REVOKE ALL ON FUNCTION orgauth_authz.fn_refresh_isolation_unit_stat(VARCHAR) FROM PUBLIC;
REVOKE ALL ON FUNCTION orgauth_authz.fn_aaois_stat_after_insert() FROM PUBLIC;
REVOKE ALL ON FUNCTION orgauth_authz.fn_aaois_stat_after_update() FROM PUBLIC;
REVOKE ALL ON FUNCTION orgauth_authz.fn_aaois_stat_after_delete() FROM PUBLIC;

DO $do$
BEGIN
    IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'orgauth_app') THEN
        GRANT EXECUTE ON FUNCTION orgauth_authz.fn_refresh_isolation_unit_stat(VARCHAR) TO orgauth_app;
        GRANT EXECUTE ON FUNCTION orgauth_authz.fn_aaois_stat_after_insert() TO orgauth_app;
        GRANT EXECUTE ON FUNCTION orgauth_authz.fn_aaois_stat_after_update() TO orgauth_app;
        GRANT EXECUTE ON FUNCTION orgauth_authz.fn_aaois_stat_after_delete() TO orgauth_app;
    END IF;
    IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'orgauth_migrator') THEN
        GRANT EXECUTE ON FUNCTION orgauth_authz.fn_refresh_isolation_unit_stat(VARCHAR) TO orgauth_migrator;
        GRANT EXECUTE ON FUNCTION orgauth_authz.fn_aaois_stat_after_insert() TO orgauth_migrator;
        GRANT EXECUTE ON FUNCTION orgauth_authz.fn_aaois_stat_after_update() TO orgauth_migrator;
        GRANT EXECUTE ON FUNCTION orgauth_authz.fn_aaois_stat_after_delete() TO orgauth_migrator;
    END IF;
END
$do$;

-- ①c 初始回填：放在 V30（按现有 authz_org_isolation_snapshot 幂等回填），
--     并与已部署环境清理 org 侧旧触发器/函数同批执行；V29 本身不再回填、不再建 org 对象。

-- -----------------------------------------------------------------------------
-- ② P0-2：集合成员计数 —— 按隔离单元预聚合
--    物化时由 CollectionMaterializationService 在同一事务内写入新 collection_version；
--    判定侧按可见单元（主体单元 ∪ 穿透目标单元）SUM 1–2 行。
--    PK 即覆盖索引；另建 INCLUDE (member_count) 覆盖索引，保证 index-only scan。
-- -----------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS orgauth_authz.collection_unit_count (
    tenant_id          VARCHAR(32) NOT NULL,
    collection_id      VARCHAR(32) NOT NULL,
    collection_version INT         NOT NULL,
    isolation_unit_id  VARCHAR(32) NOT NULL,
    member_count       INT         NOT NULL,

    CONSTRAINT pk_cuc PRIMARY KEY (tenant_id, collection_id, collection_version, isolation_unit_id),
    CONSTRAINT ck_cuc_version CHECK (collection_version >= 1),
    CONSTRAINT ck_cuc_count CHECK (member_count >= 0),
    CONSTRAINT ck_cuc_unit CHECK (btrim(isolation_unit_id) <> '')
);

DO $do$
BEGIN
    IF NOT EXISTS (SELECT 1 FROM pg_constraint
                    WHERE conname = 'ck_cuc_version'
                      AND conrelid = 'orgauth_authz.collection_unit_count'::regclass) THEN
        ALTER TABLE orgauth_authz.collection_unit_count
            ADD CONSTRAINT ck_cuc_version CHECK (collection_version >= 1);
    END IF;
    IF NOT EXISTS (SELECT 1 FROM pg_constraint
                    WHERE conname = 'ck_cuc_count'
                      AND conrelid = 'orgauth_authz.collection_unit_count'::regclass) THEN
        ALTER TABLE orgauth_authz.collection_unit_count
            ADD CONSTRAINT ck_cuc_count CHECK (member_count >= 0);
    END IF;
    IF NOT EXISTS (SELECT 1 FROM pg_constraint
                    WHERE conname = 'ck_cuc_unit'
                      AND conrelid = 'orgauth_authz.collection_unit_count'::regclass) THEN
        ALTER TABLE orgauth_authz.collection_unit_count
            ADD CONSTRAINT ck_cuc_unit CHECK (btrim(isolation_unit_id) <> '');
    END IF;
END
$do$;

CREATE INDEX IF NOT EXISTS idx_cuc_cover
    ON orgauth_authz.collection_unit_count
       (tenant_id, collection_id, collection_version, isolation_unit_id)
    INCLUDE (member_count);

-- -----------------------------------------------------------------------------
-- ③ P0-2（视图维度）：集合成员计数 —— 按策略视图 × 隔离单元预聚合
--    为什么需要：COLLECTION 策略必须绑定 view_id，判定原来还要用
--    authz_org_path_snapshot 做 EXISTS 过滤。只用 ② 会丢掉「不在该视图里的成员
--    不应计入」的语义（跨维取宽）。本表在物化时冻结视图成员关系，
--    与「集合版本不可变」一致；判定只按 (view_id, 可见单元) SUM 1–2 行。
-- -----------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS orgauth_authz.collection_view_unit_count (
    tenant_id          VARCHAR(32) NOT NULL,
    collection_id      VARCHAR(32) NOT NULL,
    collection_version INT         NOT NULL,
    view_id            VARCHAR(32) NOT NULL,
    isolation_unit_id  VARCHAR(32) NOT NULL,
    member_count       INT         NOT NULL,

    CONSTRAINT pk_cvuc PRIMARY KEY
        (tenant_id, collection_id, collection_version, view_id, isolation_unit_id),
    CONSTRAINT ck_cvuc_version CHECK (collection_version >= 1),
    CONSTRAINT ck_cvuc_count CHECK (member_count >= 0),
    CONSTRAINT ck_cvuc_view CHECK (btrim(view_id) <> ''),
    CONSTRAINT ck_cvuc_unit CHECK (btrim(isolation_unit_id) <> '')
);

DO $do$
BEGIN
    IF NOT EXISTS (SELECT 1 FROM pg_constraint
                    WHERE conname = 'ck_cvuc_version'
                      AND conrelid = 'orgauth_authz.collection_view_unit_count'::regclass) THEN
        ALTER TABLE orgauth_authz.collection_view_unit_count
            ADD CONSTRAINT ck_cvuc_version CHECK (collection_version >= 1);
    END IF;
    IF NOT EXISTS (SELECT 1 FROM pg_constraint
                    WHERE conname = 'ck_cvuc_count'
                      AND conrelid = 'orgauth_authz.collection_view_unit_count'::regclass) THEN
        ALTER TABLE orgauth_authz.collection_view_unit_count
            ADD CONSTRAINT ck_cvuc_count CHECK (member_count >= 0);
    END IF;
    IF NOT EXISTS (SELECT 1 FROM pg_constraint
                    WHERE conname = 'ck_cvuc_view'
                      AND conrelid = 'orgauth_authz.collection_view_unit_count'::regclass) THEN
        ALTER TABLE orgauth_authz.collection_view_unit_count
            ADD CONSTRAINT ck_cvuc_view CHECK (btrim(view_id) <> '');
    END IF;
    IF NOT EXISTS (SELECT 1 FROM pg_constraint
                    WHERE conname = 'ck_cvuc_unit'
                      AND conrelid = 'orgauth_authz.collection_view_unit_count'::regclass) THEN
        ALTER TABLE orgauth_authz.collection_view_unit_count
            ADD CONSTRAINT ck_cvuc_unit CHECK (btrim(isolation_unit_id) <> '');
    END IF;
END
$do$;

CREATE INDEX IF NOT EXISTS idx_cvuc_cover
    ON orgauth_authz.collection_view_unit_count
       (tenant_id, collection_id, collection_version, view_id, isolation_unit_id)
    INCLUDE (member_count);

-- -----------------------------------------------------------------------------
-- ③b 回填：既有集合的当前版本（只回填 current_version 对应版本，历史版本按需物化）
--     逐租户设置 app.current_tenant，保证 FORCE RLS 下能读到本租户快照。
-- -----------------------------------------------------------------------------
DO $do$
DECLARE
    r_tenant record;
BEGIN
    FOR r_tenant IN SELECT tenant_id FROM orgauth_core.tenant ORDER BY tenant_id LOOP
        PERFORM set_config('app.current_tenant', r_tenant.tenant_id, true);

        INSERT INTO orgauth_authz.collection_unit_count
            (tenant_id, collection_id, collection_version, isolation_unit_id, member_count)
        SELECT s.tenant_id, s.collection_id, s.collection_version,
               s.isolation_unit_id, count(*)::int
          FROM orgauth_authz.authz_collection_member_snapshot s
          JOIN orgauth_authz.authz_collection c
            ON c.tenant_id = s.tenant_id
           AND c.collection_id = s.collection_id
           AND c.current_version = s.collection_version
         WHERE s.tenant_id = r_tenant.tenant_id
         GROUP BY s.tenant_id, s.collection_id, s.collection_version, s.isolation_unit_id
        ON CONFLICT (tenant_id, collection_id, collection_version, isolation_unit_id)
        DO UPDATE SET member_count = EXCLUDED.member_count;

        INSERT INTO orgauth_authz.collection_view_unit_count
            (tenant_id, collection_id, collection_version, view_id, isolation_unit_id, member_count)
        SELECT s.tenant_id, s.collection_id, s.collection_version, h.view_id,
               s.isolation_unit_id, count(*)::int
          FROM orgauth_authz.authz_collection_member_snapshot s
          JOIN orgauth_authz.authz_collection c
            ON c.tenant_id = s.tenant_id
           AND c.collection_id = s.collection_id
           AND c.current_version = s.collection_version
          JOIN (
                SELECT DISTINCT p.tenant_id, p.view_id, p.child_id
                  FROM orgauth_authz.authz_org_path_snapshot p
                 WHERE p.tenant_id = r_tenant.tenant_id
                   AND p.valid_from <= now()
                   AND p.valid_to > now()
                   AND p.transaction_from <= now()
                   AND p.transaction_to > now()
               ) h
            ON h.tenant_id = s.tenant_id
           AND h.child_id = s.org_unit_id
         WHERE s.tenant_id = r_tenant.tenant_id
         GROUP BY s.tenant_id, s.collection_id, s.collection_version,
                  h.view_id, s.isolation_unit_id
        ON CONFLICT (tenant_id, collection_id, collection_version, view_id, isolation_unit_id)
        DO UPDATE SET member_count = EXCLUDED.member_count;
    END LOOP;
END
$do$;

-- -----------------------------------------------------------------------------
-- ④ RLS：三表 ENABLE + FORCE，策略同时给 USING 与 WITH CHECK
-- -----------------------------------------------------------------------------
ALTER TABLE orgauth_authz.isolation_unit_stat ENABLE ROW LEVEL SECURITY;
ALTER TABLE orgauth_authz.isolation_unit_stat FORCE  ROW LEVEL SECURITY;
DROP POLICY IF EXISTS p_ius_tenant ON orgauth_authz.isolation_unit_stat;
CREATE POLICY p_ius_tenant ON orgauth_authz.isolation_unit_stat
    USING (tenant_id = current_setting('app.current_tenant', true))
    WITH CHECK (tenant_id = current_setting('app.current_tenant', true));

ALTER TABLE orgauth_authz.collection_unit_count ENABLE ROW LEVEL SECURITY;
ALTER TABLE orgauth_authz.collection_unit_count FORCE  ROW LEVEL SECURITY;
DROP POLICY IF EXISTS p_cuc_tenant ON orgauth_authz.collection_unit_count;
CREATE POLICY p_cuc_tenant ON orgauth_authz.collection_unit_count
    USING (tenant_id = current_setting('app.current_tenant', true))
    WITH CHECK (tenant_id = current_setting('app.current_tenant', true));

ALTER TABLE orgauth_authz.collection_view_unit_count ENABLE ROW LEVEL SECURITY;
ALTER TABLE orgauth_authz.collection_view_unit_count FORCE  ROW LEVEL SECURITY;
DROP POLICY IF EXISTS p_cvuc_tenant ON orgauth_authz.collection_view_unit_count;
CREATE POLICY p_cvuc_tenant ON orgauth_authz.collection_view_unit_count
    USING (tenant_id = current_setting('app.current_tenant', true))
    WITH CHECK (tenant_id = current_setting('app.current_tenant', true));

-- -----------------------------------------------------------------------------
-- ⑤ 授权：双角色各一份（TD-006）；不授 DELETE / TRUNCATE
--    · 判定侧对三表只需 SELECT；
--    · 物化侧（orgauth_app）对两张集合计数表需要 INSERT/UPDATE（同版本 upsert）；
--    · isolation_unit_stat 由 authz 快照同步触发器（SECURITY DEFINER）写，
--      应用角色不写；仍授 INSERT/UPDATE 仅供运维回填，不构成运行期第二写入方。
-- -----------------------------------------------------------------------------
GRANT SELECT, INSERT, UPDATE ON orgauth_authz.isolation_unit_stat       TO orgauth_app;
GRANT SELECT, INSERT, UPDATE ON orgauth_authz.isolation_unit_stat       TO orgauth_migrator;
GRANT SELECT, INSERT, UPDATE ON orgauth_authz.collection_unit_count      TO orgauth_app;
GRANT SELECT, INSERT, UPDATE ON orgauth_authz.collection_unit_count      TO orgauth_migrator;
GRANT SELECT, INSERT, UPDATE ON orgauth_authz.collection_view_unit_count TO orgauth_app;
GRANT SELECT, INSERT, UPDATE ON orgauth_authz.collection_view_unit_count TO orgauth_migrator;

-- V7 的 ALTER DEFAULT PRIVILEGES 会给此后新建的 authz 表自动下发权限；
-- 这里显式回收删除类权限，保证「只增不改」在授权层成立。
REVOKE DELETE, TRUNCATE ON orgauth_authz.isolation_unit_stat       FROM orgauth_app;
REVOKE DELETE, TRUNCATE ON orgauth_authz.collection_unit_count      FROM orgauth_app;
REVOKE DELETE, TRUNCATE ON orgauth_authz.collection_view_unit_count FROM orgauth_app;

DO $do$
BEGIN
    IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'orgauth_audit') THEN
        GRANT SELECT ON orgauth_authz.isolation_unit_stat       TO orgauth_audit;
        GRANT SELECT ON orgauth_authz.collection_unit_count      TO orgauth_audit;
        GRANT SELECT ON orgauth_authz.collection_view_unit_count TO orgauth_audit;
    END IF;
END
$do$;

-- -----------------------------------------------------------------------------
-- ⑥ 注释（只描述机制，不写入客户口径）
-- -----------------------------------------------------------------------------
COMMENT ON TABLE orgauth_authz.isolation_unit_stat
    IS 'V29/P0-1 租户级当前隔离单元计数：/check 主键点查一行，禁止每请求更新；唯一写入方 = authz_org_isolation_snapshot 同步触发器（authz 内闭环）';
COMMENT ON COLUMN orgauth_authz.isolation_unit_stat.unit_count
    IS '该租户当前快照中 COUNT(DISTINCT isolation_unit_id)（transaction_to=infinity 且 ACTIVE）；0 表示无当前单元（判定侧按 0 处理，不回退全表 count）';

COMMENT ON TABLE orgauth_authz.collection_unit_count
    IS 'V29/P0-2 集合成员按隔离单元预聚合：物化同事务生成，判定按可见单元 SUM 1–2 行，不扫描成员快照';
COMMENT ON COLUMN orgauth_authz.collection_unit_count.member_count
    IS '该 collection_version 下落在该 isolation_unit 的成员数（物化时从成员快照聚合）';

COMMENT ON TABLE orgauth_authz.collection_view_unit_count
    IS 'V29/P0-2 集合成员按策略视图×隔离单元预聚合：保留 view_id 过滤语义，判定不读 authz_org_path_snapshot';
COMMENT ON COLUMN orgauth_authz.collection_view_unit_count.view_id
    IS '逻辑引用 → orgauth_org.org_view_definition；物化时按 authz_org_path_snapshot 冻结视图成员关系';
