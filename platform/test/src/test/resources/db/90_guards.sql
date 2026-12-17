-- OrgAuth约束测试夹具 · G-1 数据库守卫（Gate 1 Q4 裁决；对应正式迁移 V9__guards.sql，W2 实施）
--
-- 唯一 DDL 来源是 platform/sql/ V1-V8；本文件只是 V9 的前置验证，不含任何建表/建约束/建策略。
-- 默认不装载，由 -Dorgauth.db.guards=true 开启；V9 进 Flyway 后应改为默认装载。
--
-- 裁决内容：UAT-2 虚拟域隔离下沉为触发器（规则极简、违反即不可逆的数据模型污染）；
-- G-2（撤销拦截）、G-3（视图合法性）已撤销触发器提案，回到服务层，由接口级用例覆盖。
--
-- 规则（Q4 收紧版）：org_membership.org_unit_id 指向的节点，org_nature 不得为 'EMPLOYMENT'。
-- 不再判断 legal_entity_id —— 带不带发薪主体不是"能不能挂成员"的依据，一条判断更严也更简单。

CREATE OR REPLACE FUNCTION orgauth_assign.fn_membership_not_employment() RETURNS trigger
LANGUAGE plpgsql AS $$
DECLARE
  v_nature VARCHAR(16);
BEGIN
  SELECT u.org_nature
    INTO v_nature
    FROM orgauth_org.org_unit u
   WHERE u.org_unit_id = NEW.org_unit_id
     AND u.tenant_id   = NEW.tenant_id
     AND u.transaction_to = 'infinity'::timestamptz;

  IF v_nature IS NULL THEN
    RAISE EXCEPTION 'org_membership 指向的节点不存在或当前认知行缺失: %', NEW.org_unit_id
      USING ERRCODE = '23503';
  END IF;

  IF v_nature = 'EMPLOYMENT' THEN
    RAISE EXCEPTION '虚拟域隔离: org_membership 不得绑定 EMPLOYMENT 节点(%)，该节点为实体发薪主体', NEW.org_unit_id
      USING ERRCODE = '23514';
  END IF;

  RETURN NEW;
END $$;

DROP TRIGGER IF EXISTS trg_membership_not_employment ON orgauth_assign.org_membership;
CREATE TRIGGER trg_membership_not_employment
  BEFORE INSERT OR UPDATE OF org_unit_id, tenant_id
  ON orgauth_assign.org_membership
  FOR EACH ROW EXECUTE FUNCTION orgauth_assign.fn_membership_not_employment();
