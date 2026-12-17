-- =============================================================================
-- OrgAuth· V1 · 引导：扩展 + Schema 初始化
-- 依据：OrgAuth_DDL冻结包_列可变性与约束清单_v1.0-RC1（下称“冻结包”）
--       §6 排他约束（ltree / btree_gist / pgcrypto）、§7 I16（pg_trgm）
-- 执行顺序（单实例 Flyway，locations=filesystem:sql，history 表在 public）：
--       V1__bootstrap → V2__core → V3__org → V4__assign → V5__authz
--       → V6__integration → V7__rls → V8__seed
-- 幂等性：全部 IF NOT EXISTS，可重复执行
-- =============================================================================

-- -----------------------------------------------------------------------------
-- 1. Schema（命名遵循 ADR-005：orgauth_<domain>）
-- -----------------------------------------------------------------------------
CREATE SCHEMA IF NOT EXISTS orgauth_core;
CREATE SCHEMA IF NOT EXISTS orgauth_org;
CREATE SCHEMA IF NOT EXISTS orgauth_assign;
CREATE SCHEMA IF NOT EXISTS orgauth_authz;
CREATE SCHEMA IF NOT EXISTS orgauth_int;

COMMENT ON SCHEMA orgauth_core   IS 'OrgAuth-核心域（ADR-005）：租户、法人主体、人员主体、自定义字段、模块注册与授权、审计、事务性发件箱/死信';
COMMENT ON SCHEMA orgauth_org    IS 'OrgAuth-组织域（ADR-005）：视图定义、组织节点、岗位、层级关系（ltree）、变更事件/映射/影响项/互斥锁/结构快照';
COMMENT ON SCHEMA orgauth_assign IS 'OrgAuth-任职域（ADR-005）：实体任职、虚拟成员、汇报关系（双时态）';
COMMENT ON SCHEMA orgauth_authz  IS 'OrgAuth-权限域（ADR-005）：资源、权限项、角色、功能权限关系、范围策略、角色分配、决策日志（按月分区）';
COMMENT ON SCHEMA orgauth_int    IS 'OrgAuth-集成域（ADR-005）：三方系统映射（NC 等）；目录名为 integration，schema 名为 orgauth_int';

-- -----------------------------------------------------------------------------
-- 2. 扩展
--    ltree      : org_hierarchy.path 物化路径（I03 GIST(path)）
--    btree_gist : 排他约束中 VARCHAR 列 WITH = 的 GiST 操作符类（X01/X02）
--    pgcrypto   : party.id_card_no 加密列（C19）
--    pg_trgm    : party.name 模糊检索（I16，可选）
--    统一装在 public，各脚本 search_path 均包含 public
-- -----------------------------------------------------------------------------
CREATE EXTENSION IF NOT EXISTS ltree      WITH SCHEMA public;
CREATE EXTENSION IF NOT EXISTS btree_gist WITH SCHEMA public;
CREATE EXTENSION IF NOT EXISTS pgcrypto   WITH SCHEMA public;
CREATE EXTENSION IF NOT EXISTS pg_trgm    WITH SCHEMA public;

COMMENT ON EXTENSION ltree      IS 'OrgAuth：组织层级物化路径类型';
COMMENT ON EXTENSION btree_gist IS 'OrgAuth：排他约束所需的 btree/GiST 混合操作符类';
COMMENT ON EXTENSION pgcrypto   IS 'OrgAuth：证件号等敏感字段加密';
COMMENT ON EXTENSION pg_trgm    IS 'OrgAuth：人员姓名模糊检索';
