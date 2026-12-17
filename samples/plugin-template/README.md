# OrgAuth插件模板（plugin-template）

只依赖 `orgauth-spi` 的独立 Maven 工程，实现 `ScopeResolver`；不引用平台内部包、不注册
Controller、不含 DDL，能通过OrgAuth插件宿主与契约自检。

## 1. 改什么

- `manifest.json`：改 `id`、`version`、`vendor`、`description`；`spiContract` 主版本必须与平台一致（当前 `1.0`）。
- `pom.xml`：改 `groupId`/`artifactId`；编译期只保留 `orgauth-spi`（provided）。
- `src/main/java/.../TemplateScopeResolver.java`：换成你的 SPI 实现，保留 `implements ScopeResolver`。
- `src/test/java/.../TemplateScopeResolverTest.java`：改断言，`mvn test` 必须绿。
- `branding` 是白标占位，空字符串表示不覆盖平台默认值。

## 2. 打包

首次先在 `platform\backend` 安装一次 SPI 契约：

```powershell
mvn -s mvn-settings-local.xml -B -pl orgauth-spi -am -DskipTests install
```

回到本工程打包，产物固定为 `target\plugin.jar`：

```powershell
mvn -s ..\..\platform\backend\mvn-settings-local.xml -B package
```

## 3. 装入

```powershell
mkdir ..\..\plugins\plugin-template -Force
Copy-Item target\plugin.jar ..\..\plugins\plugin-template\plugin.jar -Force
Copy-Item manifest.json ..\..\plugins\plugin-template\manifest.json -Force
```

重启平台，启动日志出现 `插件已加载：plugin-template ...` 即生效；删除该目录后重启回落默认实现。

## 4. 自检

```powershell
..\..\platform\scripts\plugin-conformance.ps1 -Jar target\plugin.jar
```

五项全 PASS、退出码 0 才允许交付。生成新工程：`platform\scripts\new-plugin.ps1 -Id <id> -Vendor <vendor> -OutDir <dir>`。
