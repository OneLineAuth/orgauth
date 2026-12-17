# demo-plugin（v1.5 P1 示例）

一个只依赖 `orgauth-spi` 的独立 Maven 工程，实现 `ScopeResolver`：按 `dept_code` 前缀
（默认 `OU-DEMO-`）收窄可见组织。它不 import 平台任何内部包、不注册 Controller、不含 DDL，
因此能通过插件宿主的禁止项扫描。

## 构建

先在平台仓库安装 SPI 契约（只需一次）：

```powershell
cd platform\backend
mvn -s mvn-settings-local.xml -B -pl orgauth-spi -am -DskipTests install
```

再构建本插件（任意目录均可）：

```powershell
cd samples\demo-plugin
mvn -s ..\..\platform\backend\mvn-settings-local.xml -B package
# 产物：target\plugin.jar
```

## 安装

```powershell
mkdir ..\..\plugins\demo-plugin -Force
Copy-Item target\plugin.jar ..\..\plugins\demo-plugin\plugin.jar -Force
Copy-Item manifest.json ..\..\plugins\demo-plugin\manifest.json -Force
```

## 卸载（回落默认实现）

```powershell
Remove-Item ..\..\plugins\demo-plugin -Recurse -Force
```

重启 authz 后，启动日志会明确打印：

- 已加载：`[plugins] 插件已加载：demo-plugin v1.0.0（契约 1.0，...实现 ...DeptPrefixScopeResolver → ScopeResolver，耗时 Xms）`
- 已卸载/无插件：`[plugins] 加载完成：... 成功 0 ...；SPI 全部回落内置默认实现`

## 验证请求

详见插件加载与隔离的实现说明与验收记录。
