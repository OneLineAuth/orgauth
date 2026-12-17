# 应用线（solutions/）

> 依据：《产品治理 v1.0》§一（平台线 / 应用线双线结构）、《ADR-014 场景扩展机制》。
> 本目录与 `platform/` **平级**，是应用线交付物的唯一落点。

---

## 一、两条线的分工

| | 平台线 `platform/` | 应用线 `solutions/<customer>/` |
|:--|:--|:--|
| 目标 | 通用内核与开放能力 | 用平台满足具体客户 |
| 只放什么 | 内核服务、SDK、契约、扩展点、ADR | **配置包**与**外挂补丁包**、实施交付物 |
| 谁能改 | 平台团队 | 应用团队 |
| 绝对不能做 | 内置客户语义、为客户加枚举值、改判定顺序 | **改内核、fork 内核、写内核 DDL、绕过扩展点** |

**归属判定只有一句话**：

> 换成另一个行业客户，这条需求还成立吗？
> 成立 → 平台线（`platform/`）；不成立 → 应用线（`solutions/<customer>/`）。

判定有争议时由产品负责人裁决（《产品治理 v1.0》§四）。**不允许"先放进 platform 再说"**——那是内核分叉的起点。

---

## 二、应用线只能通过 L1 / L2 接入

分层顺序来自 ADR-014，**不许跳级**：

1. **L1 配置层（首选，零代码）**
   配置行：组织视图、授权维度、自定义字段、条件表达式参数、租户级开关。
   即时生效，不需要发布，不需要改 `platform/` 任何文件。
2. **L2 扩展点（SPI）**
   实现 `com.orgauth.spi.*`，打成 jar 交给平台加载；只贡献"集合"或"布尔值"，
   **不得返回最终 ALLOW/DENY**，不得写库、不得发外部同步调用。
3. **L3 外挂补丁包（本目录的 `ext/`）**
   在 L2 之上打包分发：多个 SPI 的组合、客户私有数据源适配、租户初始化配置包。
   独立 classloader，可回滚、可灰度。

### 红线（违反即不予合并）

- ❌ **修改内核代码**（`platform/backend`、`platform/frontend`、`platform/sdk-java` 的任何源文件）
- ❌ **fork 内核**（拷一份 platform 改源码；从此无法升级）
- ❌ **写内核 DDL**（不得携带 Flyway 脚本，不得 `ALTER`/`CREATE` 内核表；DDL 只能由平台线版本化发布）
- ❌ shading / 覆盖 `com.orgauth.*` 内核同名类
- ❌ 修改内核 `application.yml`
- ❌ 引用内核 `infra` / `domain` / `app` 包（ArchUnit A13 会拦截）
- ❌ 在内核 Java 里写 `if ("客户编码".equals(tenantId))` 之类的分支

### 允许的形态

- ✅ `config/` 下的配置包（YAML / JSON / CSV / 初始化数据），通过管理端或导入工具灌入
- ✅ `ext/` 下的 SPI 实现 jar + `extension.yaml`
- ✅ 基于 `contract` / `sdk` 编写的客户适配代码
- ✅ 实施文档、验收脚本、客户侧数据映射表

---

## 三、目录约定

```text
solutions/
  README.md                 # 本文件：双线规则（不要改）
  _template/                # 新客户复制这一份
    README.md               # 客户交付物清单
    config/                 # L1 配置包占位
    ext/                    # L3 外挂补丁包占位
  <customer>/               # 一个客户一个目录，用小写英文/数字/短横线
    README.md
    config/
    ext/
```

**客户目录命名**：小写 ASCII（`acme`、`t-acme`），**不要用中文**、不要用空格。
目录名会进 `extension.yaml` 的 `extension_id`、日志与发版包名，必须是稳定的技术标识。

---

## 四、门禁（自动，不靠自觉）

| 门禁 | 内容 | 位置 |
|:--|:--|:--|
| **A12** | 平台代码 `com.orgauth..` 不得依赖 `solutions..` | `platform/backend/orgauth-archtest` |
| **A13** | `solutions..` 只能依赖 `com.orgauth.contract..` 与 `..sdk..`，不得依赖内核 `infra`/`domain`/`app` | 同上 |
| **禁词门禁** | 内核 Java / 迁移 SQL / SDK 不得出现客户专有名词（口径名、客户名等） | `platform/ci.ps1` §5c |

禁词命中的唯一放行方式是**行级白名单**：在文件中写一行 `# 禁词白名单`（SQL `--`、Java `//` 亦可），
该行之后的同行内容不再扫描。**白名单只允许用于 ADR 文档与测试 fixture，不得用于生产代码。**

---

## 五、新客户上线流程（最小集）

1. 复制 `_template/` 为 `solutions/<customer>/`；
2. 先在 L1 穷尽配置，配置表达不了才写 L2；
3. L2 需要分发到客户现场时，才打 L3 包进 `ext/`；
4. 跑 `platform/ci.ps1`（ArchUnit A12/A13 + 禁词门禁必须全绿）；
5. 架构师签字 → 产品负责人验收交付物 → 登记 `extension_registry`。

> **本目录不存平台代码。** 如果在这里发现需要改 `platform/` 的地方，正确做法是回到平台线提需求，
> 用 L1/L2 的正式扩展点承接，而不是在应用线里打补丁。
