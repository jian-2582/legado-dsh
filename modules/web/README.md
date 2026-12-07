# 阅读web端
 使用vue3 web书架和web源编辑
## 路由
* http://localhost:8080/ 书架
* http://localhost:8080/#/bookSource 书源编辑
* http://localhost:8080/#/rssSource 订阅源编辑

## 兼容性

| ![IE](https://cdn.jsdelivr.net/npm/@browser-logos/edge/edge_32x32.png) | ![Firefox](https://cdn.jsdelivr.net/npm/@browser-logos/firefox/firefox_32x32.png) | ![Chrome](https://cdn.jsdelivr.net/npm/@browser-logos/chrome/chrome_32x32.png) | ![Safari](https://cdn.jsdelivr.net/npm/@browser-logos/safari/safari_32x32.png) |
| ---------------------------------------------------------------------- | --------------------------------------------------------------------------------- | ------------------------------------------------------------------------------ | ------------------------------------------------------------------------------ |
| Edge ≥ 85                                                              | Firefox ≥ 79                                                                      | Chrome ≥ 85                                                                    | Safari ≥ 14.1                                                                    |

## 开发
> 需要阅读app提供后端服务

```bash
pnpm dev
```


## 构建与校验

请使用符合 `package.json` 中 `engines.node` 的 Node.js 版本。CI 使用 Node.js 22 和 pnpm 9.15.9，本地可沿用这组版本。

```bash
pnpm install --frozen-lockfile
pnpm lint
pnpm audit:prod
pnpm build
```

`pnpm build` 会依次运行测试、生成 `dist`、检查 TypeScript 类型，并将完整产物同步到 `app/src/main/assets/web/vue`；本地和 CI 行为相同。仅生成前端产物可运行 `pnpm build-only`，单独同步已有产物可运行 `pnpm sync:assets`。同步会先复制到临时目录，再替换旧资源；复制或替换失败会报错并保留或恢复旧资源。

## DSH 网页助手

打开书架或阅读页右下角的「DSH 助手」，进入全屏工作台。工作台复用手机上的 DSH Web UI 与运行时，共用会话、模型配置和 MCP 阅读工具。

- 手机需开启 Web 服务；首次安装 DSH、模型配置和系统权限授权需先在手机端完成。
- 阅读页可携带当前书籍、章节和选中文本；可用「携带阅读位置」开关关闭发送。章节索引使用目录的原始 `index`。
- 对话结束、点击「刷新正文」或返回阅读时，重新读取当前已加载的章节，尽量保留阅读位置。
- 返回阅读时保留已打开的 DSH 页面及连接，再次进入恢复原会话、草稿和界面位置；只有首次打开、连接失败后重试或手动「重新连接」才重新加载。刷新整个网页仍会重新初始化。
- 网页通过现有 WebSocket 端口（默认 Web 服务端口 + 1）访问 DSH 网关。跨设备访问时需同时连通这两个端口。
- 网关继承「Web 与 MCP 访问令牌」设置，内部运行时登录凭证由手机保管。首次连接采用短期、单次票据；浏览器会话有时限，失效后点击「重新连接」。
- 手机首次安装、系统权限等原生界面仍需在手机上操作。

控制接口为 `/dsh/status`、`/dsh/start`、`/dsh/connect`；网关转发 HTTP 和 `/api/remote.mux` WebSocket，不启动额外的 Flutter 引擎。
