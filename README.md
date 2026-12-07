# Legado · DSH

Legado 是一款免费的 Android 平台开源小说阅读器。本仓库是它的**下游分支**，在官方版本
之上集成了 DSH Go 引擎，并补充了章节编辑、MCP 工具服务等能力。

| 项目 | 地址 |
| --- | --- |
| 上游仓库 | https://github.com/LegadoTeam/legado |
| 本分支仓库 | https://github.com/jian-2582/legado-dsh |

> 本分支**不是**官方发布渠道。包名为 `io.jian2582.legado`，可与官方版并存安装；
> 两者数据完全独立，不共享书库与阅读进度。

## 相对上游的主要改动

**DSH Go 引擎**
把 dsh-Go 的 Flutter 界面与 PRoot 运行时内置进宿主，取代依赖项目外临时工程的做法。
`upstream.json` 锁定上游提交、Flutter 版本与 Maven 坐标，`prepare_build.py` 负责校验与
重打包运行时。

**章节内容编辑**
新增可视化改稿界面，支持草稿自动落盘与撤回，并列出实际生效的净化规则，便于排查
替换冲突。

**MCP 工具服务**
以 MCP 协议对外暴露书籍、章节、搜索、规则、改写与朗读视图等能力，写入路径统一受
写保护约束。

**视频关联、笔记本与内容搜索**
书籍可关联视频内容；笔记本页面支持分区阅读；内容搜索支持定向范围与记忆上次范围。

## 构建

### 环境准备

- JDK 21
- Android SDK（compileSdk 36）
- Python 3.11+
- `curl`、`npm`
- Flutter SDK：版本须与 `dsh/upstream.json` 一致（当前 3.47.9）

### 构建步骤

```powershell
# 1. 校验并准备 DSH 运行时（首次会拉取固定基线的官方发行版并重打包）
python dsh/prepare_build.py --flutter-sdk '<Flutter SDK 目录>'

# 2. 构建宿主
.\gradlew.bat :app:assembleAppDebug
```

`prepare_build.py` 的完整说明见 [dsh/README.md](dsh/README.md)。

### 签名（仅正式包需要）

`assembleAppRelease` 依赖以下 Gradle 属性：

- `RELEASE_STORE_FILE`
- `RELEASE_STORE_PASSWORD`
- `RELEASE_KEY_ALIAS`
- `RELEASE_KEY_PASSWORD`

```powershell
.\gradlew.bat :app:assembleAppRelease `
  -PRELEASE_STORE_FILE=<keystore 路径> `
  -PRELEASE_STORE_PASSWORD=<存储密码> `
  -PRELEASE_KEY_ALIAS=<别名> `
  -PRELEASE_KEY_PASSWORD=<密钥密码>
```

**请务必备份 keystore**：一旦丢失，已发布的旧版本将无法通过新包覆盖升级。

## 与上游同步

```bash
git remote add upstream https://github.com/LegadoTeam/legado.git
git fetch upstream
git rebase upstream/master
```

## 许可证与声明

- 本项目主体沿用上游 **GNU GPL v3**，见 [LICENSE](LICENSE)。
- `third_party/dsh-go` 采用 **GNU AGPL v3**，见 [third_party/dsh-go/LICENSE](third_party/dsh-go/LICENSE)。
- 依据 GPLv3 第 13 条，本仓库作为与 AGPLv3 组件的结合作品，**整体按 AGPL-3.0 分发**。
  若分发本项目的 APK，须同时提供对应源码（即本仓库的对应提交），并保留 Legado 作者与
  dsh-Go 作者的署名及许可证原文。
- 其余第三方组件许可见 `third_party/` 与 `app/src/main/assets/licenses/`。

本项目为社区分支，非官方发布，与 Legado 原作者无隶属关系。

## 致谢

感谢上游作者与以下开源项目：

> * org.jsoup:jsoup
> * cn.wanghaomiao:JsoupXpath
> * com.jayway.jsonpath:json-path
> * com.github.gedoor:rhino-android
> * com.squareup.okhttp3:okhttp
> * com.github.bumptech.glide:glide
> * org.nanohttpd:nanohttpd
> * org.nanohttpd:nanohttpd-websocket
> * cn.bingoogolapple:bga-qrcode-zxing
> * com.jaredrummler:colorpicker
> * org.apache.commons:commons-text
> * io.noties.markwon:core
> * io.noties.markwon:image-glide
> * com.hankcs:hanlp
> * com.positiondev.epublib:epublib-core
> * com.github.Moriafly:LyricViewX
> * io.github.rosemoe:editor
