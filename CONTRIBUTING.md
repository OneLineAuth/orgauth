# 贡献指南

感谢参与 OrgAuth。提交之前请先读完本页——本项目对"契约先行"和"贡献授权"有硬性要求。

## 开发环境

| 组件 | 版本 |
|:--|:--|
| JDK | 17 |
| Maven | 3.9+ |
| Node.js | 18.18+（`platform/frontend`） |
| pnpm | 与 Node 18+ 配套的版本 |
| PostgreSQL | 13+（本地/CI 均可；生产按现场版本） |
| bash / git（发布脚本） | bash ≥ 4.0、git ≥ 1.8.5（CentOS 7 默认 1.8.3 不支持 `git -C`，脚本已改用 `cd &&`；无 git 的公开树用 `--no-git`） |

### 商业模块（`-Pcommercial`）

- `orgauth-license` 是商业模块，**不在公开树、也不在默认 `<modules>`**；公开树默认 `mvn package` 不应构建它。
- 改动 `orgauth-spi` 的 `LicensePort` 后，必须跑：
  `mvn -q -Pcommercial -pl orgauth-license -am test`
- 发布前必须显式跑一次 commercial profile（否则商业模块会长期不编译而腐烂）。
- `mvn install` 前先停掉正在运行的服务，否则 Windows 会因 jar 被占用报 `PluginExecutionException`。
- ArchUnit 的许可边界反例使用测试桩 `com.orgauth.license.LeakTarget`；**公开构建只覆盖到桩**，真实商业 jar 需 `-Pcommercial` 构建后再验证。
后端为多模块 Maven 工程（`platform/backend`），数据库 DDL 的单一来源是 `platform/sql`
（模块内不得自带迁移脚本）。前端在 `platform/frontend`，Vue 3 + Vite + TypeScript。

## 提交前门禁

以下四项必须全部通过，缺一项审核会拦：

```bash
# 1) 架构规则（跳过需要真库的组织变更迁移用例）
mvn -pl orgauth-archtest -am test \
  '-Dtest=!com.orgauth.org.move.**' \
  '-Dsurefire.failIfNoSpecifiedTests=false'

# 2) 建库正确（在干净的本地库上跑 44 个迁移）
#    platform/sql/run-all.ps1（Windows） / run-all.sh（Linux/macOS）
#    要求：checks/verify.sql 全 PASS、checks/orphan_check.sql 末行为 0
```

```powershell
# 3) 前端类型检查（依赖按锁文件安装，保证可复现）
cd platform/frontend
pnpm install --frozen-lockfile
pnpm run typecheck

# 4) 仓库自检（若改动了导出清单或治理文件）
powershell -File platform/scripts/release/verify-public.ps1 -Target <导出目录>
```

> 数据库迁移脚本必须可重复执行（幂等）。改了 DDL 就要同步 `checks/verify.sql` 与
> `run-all.ps1` 的清单；遗漏会被 `run-all.ps1` 的孤儿迁移检查直接拒绝。

## 契约改动规则（硬规矩）

**先改契约、后改代码，且分两个提交。**

- "契约"指 `platform/docs/契约/**` 与各服务对外接口的冻结字段/语义；
- 契约提交信息形如 `docs(contract): §x.y ...`，代码提交紧随其后；
- 同一个 PR 里契约与实现可以并存，但**必须是两个提交**，便于单独回滚。

新增 `reason` 前缀、错误码、响应键都属于契约改动，不能"先实现再补文档"。

> **唯一例外**：确属同一个不变量（例如一次纯改名）时，可显式豁免并把原因写进环境变量：
>
> ```bash
> ALLOW_MIXED=1 ALLOW_MIXED_REASON='纯改名：一个不变量，拆开会产生半新半旧状态' git commit ...
> ```
>
> 钩子会打印原因并放行；没有 `ALLOW_MIXED_REASON` 仍然拒绝。

## 贡献授权

提交 Pull Request 即表示你同意：你的贡献以 Apache-2.0 许可授权给本项目，
**并且**授予维护者将你的贡献用于本项目商业版的永久、全球、免版税、不可撤销的许可。
若不接受此条，请不要提交 PR。

> 这一条是"开源核心 + 商业版"双轨所必需的：没有它，商业版就无法合法使用你的贡献。

## DCO（Developer Certificate of Origin）

每个提交必须带 `Signed-off-by`：

```bash
git commit -s -m "feat(authz): ..."
```

`-s` 会在提交信息末尾追加：

```
Signed-off-by: Your Name <you@example.com>
```

它表示你确认自己有权按上述许可提交这份贡献。CI 会检查缺失 `Signed-off-by` 的提交。

## 代码风格与边界

- 不改动与本 PR 无关的文件；不提交构建产物（`target/`、`node_modules/`、`dist/`）；
- 不新增依赖除非在 PR 描述里说明理由与替代方案；
- 判定内核不得依赖运营面（多租户运营、审计报表、可视化配置中心属于商业版，见 `OPEN_CORE.md`）；
- 安全漏洞不要开公开 issue，按 `SECURITY.md` 的渠道报告。
