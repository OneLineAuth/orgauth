# <客户名称> 应用线交付物（模板）

> 复制本目录为 `solutions/<customer>/` 后填写。**不要在本目录直接实施客户内容。**
> 规则见上级 [`solutions/README.md`](../README.md)；平台线代码在 `platform/`，本目录只放配置包与外挂包。

---

## 一、基本信息

| 项 | 内容 |
|:--|:--|
| 客户名称 | `<客户全称>` |
| 客户目录 | `solutions/<customer>/`（小写 ASCII，稳定不变） |
| 行业 | `<行业>` |
| 平台版本 | `>= <x.y>, < x.z`（对应 `extension.yaml.requires_kernel`） |
| 应用线负责人 | `<姓名/角色>` |
| 架构师签字 | `<签字/日期>` |
| 产品负责人验收 | `<签字/日期>` |

---

## 二、交付物清单

> 每条都必须落盘在本目录内；**不得包含对 `platform/` 源文件的修改**。

### 2.1 配置包（`config/`，L1）

| # | 交付物 | 承载机制 | 文件 | 已交付 |
|:--|:--|:--|:--|:--:|
| 1 | 组织视图定义 | `org_view_definition` | `config/org-views.yaml` | ☐ |
| 2 | 授权维度定义 | `scope_dimension` | `config/scope-dimensions.yaml` | ☐ |
| 3 | 授权策略与规则值 | `scope_policy.scope_rule_value` | `config/scope-policies.yaml` | ☐ |
| 4 | 自定义字段 | `custom_field_schema` | `config/custom-fields.yaml` | ☐ |
| 5 | 租户级开关 | 租户配置 | `config/tenant-settings.yaml` | ☐ |
| 6 | 初始化数据（组织/人员/岗位） | 导入工具 | `config/seed/*.csv` | ☐ |
| 7 | 显示名与文案 | 配置行 | `config/i18n.yaml` | ☐ |

### 2.2 外挂补丁包（`ext/`，L3）

| # | 交付物 | 说明 | 文件 | 已交付 |
|:--|:--|:--|:--|:--:|
| 1 | SPI 实现 jar | 命名 `orgauth-ext-<vendor>-<name>-<ver>.jar` | `ext/*.jar` | ☐ |
| 2 | 扩展清单 | `extension_id` / `contract_version` / `requires_kernel` / `spi_points` / `tenant_scope` | `ext/extension.yaml` | ☐ |
| 3 | 契约测试用例 | 每 SPI ≥ 8 条，含 ≥ 3 条失败用例（fail-closed） | `ext/golden/*.json` | ☐ |
| 4 | 配置 schema | `extension.yaml` 的 `config_schema` | `ext/config-schema.json` | ☐ |

### 2.3 实施交付物

| # | 交付物 | 说明 | 已交付 |
|:--|:--|:--|:--:|
| 1 | 客户场景映射表 | 客户口径 → 平台维度/视图/策略（只写映射，不写代码分支） | ☐ |
| 2 | 部署与回滚说明 | 含扩展包版本目录、激活/回滚步骤 | ☐ |
| 3 | 验收用例与结果 | 对照客户的验收口径逐条留痕 | ☐ |
| 4 | 运维交接单 | 监控指标、告警阈值、排障入口 | ☐ |

---

## 三、红线自查（提交前逐项打勾）

- ☐ 本目录**没有**修改 `platform/` 下任何源文件
- ☐ 本目录**没有** fork 内核，**没有**携带任何 Flyway / DDL 脚本
- ☐ 扩展包**没有** shading 或覆盖 `com.orgauth.*` 同名类
- ☐ 扩展包**没有**引用内核 `infra` / `domain` / `app` 包（A13）
- ☐ 所有客户语义只出现在 `config/` 配置行、L2 实现类、`ext/` 包内
- ☐ 没有新增/修改内核枚举值或 DDL `CHECK` 集合（如需，走平台线 ADR）
- ☐ 禁词门禁（`platform/ci.ps1` §5c）0 命中
- ☐ 扩展失败语义为 **fail-closed**（算不出来 = 拒绝，不是放行）
- ☐ 每个 SPI 的契约测试已跑通，且包含失败用例
