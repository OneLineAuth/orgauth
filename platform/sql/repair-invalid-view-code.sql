-- ============================================================================
-- 修复历史非法组织视图编码（view_code 不匹配 ^[A-Z][A-Z0-9_]*$）
--
-- 背景：新建视图表单已在前端即时校验、后端 DTO 也按同一正则拒绝；但历史库里
-- 可能已经存在“测试架构”这类中文编码。view_code 是组织树查询/授权维度/审计
-- 的定位键，必须改成合法值。view_code 创建后不可改（API 设计），因此修复只能
-- 走本脚本；改完后刷新「组织架构 → 视图管理」即可继续使用。
--
-- 用法：
--   1) 先执行“第 1 步”找出所有非法行；
--   2) 把第 2 步 VALUES 里的 (旧编码, 新编码, 租户) 换成实际值；
--      新编码必须唯一、符合 ^[A-Z][A-Z0-9_]*$ 且长度 1–32；
--   3) 在同一事务里执行第 2 步；脚本按 tenant_id + 旧编码精确定位。
--
-- 注意：不要直接 UPDATE 成 view_name 的中文值；本脚本不会自动把中文转写，
-- 避免生成 VIEW_ 这类无法阅读的编码。
-- ============================================================================

-- 第 1 步：体检（应返回 0 行）
SELECT tenant_id, view_code, view_name, is_active
  FROM orgauth_org.org_view_definition
 WHERE view_code !~ '^[A-Z][A-Z0-9_]*$'
    OR length(view_code) > 32
 ORDER BY tenant_id, view_code;

-- 第 2 步：按映射修复（示例，执行前替换旧/新编码）
BEGIN;

WITH mapping(tenant_id, old_code, new_code) AS (
    VALUES
        ('T-DEMO', '测试架构', 'PROJECT')
)
UPDATE orgauth_org.org_view_definition v
   SET view_code = m.new_code
  FROM mapping m
 WHERE v.tenant_id = m.tenant_id
   AND v.view_code = m.old_code
   AND m.new_code ~ '^[A-Z][A-Z0-9_]*$'
   AND length(m.new_code) <= 32
   AND NOT EXISTS (
       SELECT 1
         FROM orgauth_org.org_view_definition x
        WHERE x.tenant_id = m.tenant_id
          AND x.view_code = m.new_code
   );

-- 确认 0 行非法后提交；若仍有非法行，ROLLBACK 后补映射重跑。
SELECT tenant_id, view_code, view_name
  FROM orgauth_org.org_view_definition
 WHERE view_code !~ '^[A-Z][A-Z0-9_]*$'
    OR length(view_code) > 32;

COMMIT;
