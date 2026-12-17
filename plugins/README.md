# plugins/ — 二开插件目录

每个子目录一个插件：

```
plugins/
  <plugin-id>/
    plugin.jar
    manifest.json
```

`manifest.json` 必填字段：

```json
{
  "id": "demo-plugin",
  "version": "1.0.0",
  "spiContract": "1.0",
  "vendor": "ISV 名称",
  "description": "插件说明",
  "enabled": true,
  "implementations": ["com.example.isv.MyScopeResolver"]
}
```

- `spiContract` 主版本必须等于平台（当前 `1.0`），否则拒载。
- `implementations` 可省略；省略时读取 `plugin.jar` 内
  `META-INF/services/com.orgauth.spi.<SpiType>`。
- 插件之间默认不可见；父 ClassLoader 只开放 JDK、`orgauth-spi`、`orgauth-contract`、
  SLF4J 与 Spring 的 `@Order` 注解。

可选 `branding`（v1.5 P2 白标）：只能声明下面 7 个键，且**只对成功加载的插件生效**；
部署级配置（`orgauth.brand.*` / `ORGAUTH_BRAND_*`）优先级更高。

```json
{
  "branding": {
    "product_name": "示例产品名",
    "logo_url": "https://cdn.example.com/logo.png",
    "theme_primary": "#0f766e",
    "login_title": "示例登录标题",
    "login_subtitle": "示例登录说明",
    "footer_text": "示例页脚",
    "favicon_url": "https://cdn.example.com/favicon.ico"
  }
}
```

目录可通过 `orgauth.plugins.dir`（默认 `./plugins`）配置。**相对路径按 jar 所在目录解析**
（开发态 classpath 是 `target/classes` 目录时回落到进程工作目录），不再按“从哪个目录敲 `java -jar`”
解析；启动日志会打印解析后的绝对路径与来源（配置/默认）。

从仓库根目录部署、jar 与 `plugins/` 同级时默认即可；从 `platform/backend` 启动
（如 `platform/backend/start-all.ps1`，jar 在 `<module>/target/`）时相对路径指向
`target/plugins`，请显式设置 `ORGAUTH_PLUGINS_DIR` 为**绝对路径**（如 `D:\myProject\00-OrgAuth\plugins`）。
目录不存在不会阻断启动，但会打 WARN「插件目录不存在…请把 orgauth.plugins.dir 设置为绝对路径」。

本目录默认留空（不改变平台默认行为）。示例插件见 `samples/demo-plugin/`；
一键实测见 `platform/scripts/plugin-demo-e2e.ps1`（会自动安装、验证、再删除）。
