# 契约检查器违规样例（v1.5 P4）

四个最小插件样例，用于验证 `platform/scripts/plugin-conformance.ps1` 能**准确**指出违规项：

| 目录 | 预期 | 命中的检查项 |
|:--|:--|:--|
| `good/` | 退出码 0 | 五项全 PASS |
| `controller/` | 退出码 5 | 仅第 2 项 FAIL：`@RestController` |
| `infra/` | 退出码 5 | 仅第 3 项 FAIL：引用 `com.acme.platform.infra` |
| `ddl/` | 退出码 5 | 仅第 4 项 FAIL：字符串 `CREATE TABLE` |

样例不提交 jar。一键编译、打包、断言：

```powershell
.\platform\scripts\plugin-conformance-selftest.ps1
```

脚本用 JDK 自带 `javac`/`jar` 在 `_tmp/plugin-conformance-selftest/` 生成插件包，逐个调用检查器，
并断言退出码与 FAIL 项编号；全部符合预期时退出 0。
