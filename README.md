# Legado · DSH

**一个能自己动手改书的阅读器。**

Legado 是 Android 上最完整的开源阅读器之一。本仓库是它的下游分支，在上游全部阅读能力之上，
内置了 **DSH（DeepSeek Harness）** ——一套跑在手机本地的 AI 代理运行时。融合之后，阅读器
第一次有了「知道自己正在读哪一章哪一段、并且真的能读写这本书」的助手。

| | |
| --- | --- |
| 上游仓库 | https://github.com/LegadoTeam/legado |
| 本分支仓库 | https://github.com/jian-2582/legado-dsh |
| 包名 | `io.jian2582.legado`（release：`io.jian2582.legado.releaseA`） |
| 应用名 | Legado·DSH / 阅读·DSH / 閱讀·DSH |
| 许可证 | AGPL-3.0（见文末说明） |
| 支持架构 | `arm64-v8a` |
| 当前基线 | dsh-Go 1.7.0 @ `198ecccd` · Flutter 3.47.9 |

> 本分支**不是**官方发布渠道。包名与上游不同，可与官方版并存安装；两者数据完全独立，
> 不共享书库、阅读进度与设置。
>
> 本仓库以**源码形式**提供，不提供预编译 APK。构建方式见下文。

---

## 一、为什么要有这个分支

上游对功能边界收得很紧：它是一个阅读器，不是工作台。这个克制是对的，也是它能长期稳定的原因。
但真实读网文的人，有一批上游**不会做、也不该做**的事：

- 一章正文里混着广告残留、错字、硬断行。手工改一章可以，改一千章不可能。
- 书源突然失效，得自己去翻 JS、猜选择器、看请求日志。
- 想知道「这本书三百章之后到底崩没崩」，但没人替你翻完。

这些活的共同点是：**需要理解文本、需要批量动手、需要反复试错**。它们不适合塞进阅读器本体，
但很适合交给一个跑在本地、能调用宿主能力的代理。

所以本分支的做法是：**上游的能力一个不动，代理作为可选的一层挂在旁边。** 不用它的时候，
你看到的仍然是一个正常的 Legado。

---

## 二、DSH 是什么

DSH 是 **DeepSeek Harness** 的手机端实现：Flutter 写的界面，加一个 PRoot 起来的 Linux 环境
（Ubuntu 24.04 + Node 24 + DSH 运行时）。它本质上是一个**跑在你手机里的 AI 工作台**——能执行
命令、读写文件、调用工具、连续多轮做事，模型 API 由你自己填。

上游 dsh-Go 是一个**独立 App**。本分支做的事，是把它从「另一个 App」变成「宿主里的一个模块」：

- Flutter 界面从仓库内源码构建，产出 AAR 被宿主直接依赖
- Linux 运行时（rootfs）打包进宿主 APK，首次启动解包
- 两侧通过宿主自己的 MCP 服务与 WebSocket 网关对话

结果就是：**一个 App，两套界面，共用一份书库。**

---

## 三、融合之后，相比上游多了什么

### 1. AI 知道你在读什么，不用你复制粘贴

在上游，想让 AI 帮你分析一章，流程是：选中 → 复制 → 切到 AI App → 粘贴 → 切回来。
本分支把这个流程删掉了。

在阅读页唤起助手，它会自动拿到当前的结构化上下文：

```
书名 / 作者 / 章节序号 / 章节标题 / 段内位置 / 目录总数 / 正文
```

不是把一大坨文本丢过去，而是带结构的位置信息。所以它能回答「上一章那个人叫什么」、
「把这一段的描写改得更冷一点」，也能理解「往后翻三章」这种指代。

网页阅读页同样支持——右上角有「携带阅读位置」开关，关掉就不带正文，只带位置。

### 2. 它不只聊天，它能动手改

这是与「外挂一个 AI App」最本质的差别。宿主对外暴露了一个 **MCP 工具服务**（默认路径 `/mcp`，
请求头 `X-Legado-Token` 鉴权），把阅读器的内部能力拆成六十余个工具：

| 域 | 能力举例 |
| --- | --- |
| 书架 | 查书架、分组、书籍详情、统计、加入本地书 |
| 章节 | 读单章 / 读多章 / 章节目录编辑 / 批量改目录 / 差异对比 |
| 正文 | 读正文、写回、批量写回、分页与段落统计、断行合并、段落重排 |
| 搜索 | 全书检索、跨书搜索、搜索索引建立与丢弃 |
| 书源 | 增删改查、检查可用性、调试、执行 JS、读取 HTTP 日志、Cookie 管理 |
| 规则 | 替换规则、正则变换、规则订阅、改名正则 |
| 改写 | 批量替换、扩写、文本变换、生成式改写（带质检） |
| 朗读 | 触发朗读、朗读配置、TTS 请求 |
| 记录 | 书签、笔记、划线、阅读历史评论、快照与回滚 |
| 视图 | 渲染视图、布局度量、导航、设置读取 |

一个典型的连续动作可以是：**查书架 → 定位到第 412 章 → 全书检索某个词 → 批量替换 → 写回 → 建快照**。
整个过程在设备本地闭环，正文不出机器（除了你自己选的模型 API）。

### 3. 改稿有护栏 —— 这条最要紧

让 AI 写正文，最大的风险不是写得差，是**写坏了你还不知道**。所以本分支的写回路径不是裸的。

**其一，指纹校验（防陈旧写）。**
每次读取正文会算出内容指纹。写回时必须带上原指纹；如果这期间正文已经变了（你手改过、
换了源、上游更新了），指纹对不上，写入被拒绝。这挡住了「AI 拿着一小时前的稿子覆盖你刚改完的内容」
这类最难查的事故。

**其二，生成式体检（防写坏）。**
模型返回的稿子会先过一遍检查，只拦「明显写坏了」，不评判文笔：

| 检查项 | 判据 |
| --- | --- |
| 字数骤降 | 原稿 ≥200 字，新稿少了 25% 以上且超过 200 字 → 疑似漏段或被截断 |
| 末尾截断 | 原稿收尾是完整句，新稿却停在半句 → 疑似输出被上限砍断 |
| 相似度过低 | 原稿 ≥300 字，3-gram 相似度 <30% → 疑似整章换稿或串章 |
| 模型复读 | 同一长行重复出现，或相邻两行一模一样 |
| 标签被吞 | EPUB 缓存正文的 XHTML 标签数量腰斩，或 `<` 多于 `>` |

另外两条**只提示不拦截**：字数暴涨 25% 以上（可能重复生成）、相似度 >99.5%（这次可能白跑了）。
阈值一律偏宽松——宁可漏拦，也不误伤正常的润色。真要大幅重写，有 `force` 兜底。

**其三，草稿与撤销。**
编辑中的稿子自动落盘，退出不丢；编辑器支持逐次撤回 / 重做，撤回粒度是「一次输入」而不是整段。

### 4. 书源调试终于有了搭手的

上游调试书源，靠的是「改一行 → 点调试 → 看报错 → 再改」。本分支多了一套工具：
执行任意 JS、检查书源可用性、拉 HTTP 日志、看 JS 运行时能力清单、直接改源并存回。

更实质的是脚本引擎本身也被动过：**Rhino 升到 1.7.14，并加了现代编译器与异步运行时**
（`RhinoModernCompiler` / `RhinoAsyncRuntime`）。书源现在可以写 `let` / `const`、箭头函数、
模板字符串、`Promise` 与 `await`，不必再退回 ES5 的写法绕。异步运行时有明确的挂起检测
（`Promise is pending without an active request or timer`），不会静默卡死。

### 5. 网页端是另一个完整入口

手机开 Web 服务，电脑浏览器打开就能用。网页侧不只有阅读器：

- **DSH 助手**以侧栏或全屏工作台的形式出现在阅读页旁，可携带阅读位置
- 阅读位置、正文、工具回执通过 `POST /dsh/reading-context` 双向同步
- 正文未变时可省略 `content`；服务端丢了正文（会话 30 秒未更新或进程重启）会在响应里
  回 `needsContent: true`，网页下次心跳自动补发
- 页面卸载即停心跳；迟到的响应不会重新开启轮询或误执行命令
- 协议 DTO 用 Gson 字段名并做 DEX 字段校验，防止 Release 混淆破坏两端互通

截断正文时不会切开有效代理对——Emoji 不会变成半个字符。

### 6. 两个 App 真正融成一个

这是「内嵌」和「装两个 App」的实际差距，细节都在这些地方：

| 事项 | 处理方式 |
| --- | --- |
| 桌面图标 | 阅读 11 种入口与 DSH 4 种图标共用配额，切换时先启用目标再迁移快捷方式，最后关旧入口 |
| 最近对话 | 只更新 `chat:` 前缀的快捷方式，清空对话不清阅读入口，阅读启动不覆盖已有对话 |
| 网络策略 | 全应用只用宿主一份 `network_security_config.xml`，DSH 不声明第二份以免静默覆盖 |
| 前台服务 | 已停止的引擎收到过期前台服务请求时，仍先履行 `startForegroundService` 契约，避免系统杀整宿主 |
| 权限弹窗 | 自动恢复或 DSH 启动的阅读 MCP 服务不弹通知/电池说明，避免遮住引导页；其他交互服务保留首次说明 |
| 安全模式 | 安全模式不注入阅读工具；阅读工具本身的权限仍由 DSH preset 与确认机制控制 |

---

## 四、一张表看完差别

| 维度 | 上游 Legado | 本分支 |
| --- | --- | --- |
| 定位 | 纯粹的阅读器 | 阅读器 + 本地 AI 工作台 |
| AI 能力 | 无 | 内置 DSH，本地运行，自填 API |
| AI 能否读写书库 | — | 可以，经 MCP 工具（60+） |
| 阅读位置上下文 | — | 自动携带（书/章/段/正文） |
| 改稿安全 | — | 指纹防陈旧写 + 五项质检 + 草稿撤销 |
| 章节可视化编辑 | 无 | 有（含生效净化规则对照） |
| 书源脚本 | Rhino ES5 为主 | Rhino 1.7.14 + 现代编译器 + Promise/await |
| 视频 | 无关联 | 书源可解析相关视频，边读边看 |
| 网页端 | 有阅读页 | 阅读页 + 笔记本 + 探索 + 内容搜索 + DSH 助手 |
| 桌面入口 | 一套 | 阅读与 DSH 共用配额统一管理 |
| 分发形态 | APK | 源码（自行构建） |
| 许可证 | GPL-3.0 | AGPL-3.0（因结合 AGPL 组件） |

---

## 五、DSH 之外的其他改动

| 功能 | 说明 |
| --- | --- |
| **章节内容编辑** | 独立的改稿界面，可视化编辑正文；草稿自动落盘、逐次撤回重做；并列出**实际生效的净化规则**，方便排查「为什么这句被替换了」 |
| **内容搜索** | 搜索支持定向范围（本书 / 本章 / 指定章节区间），并记住上次用的范围 |
| **视频关联** | 书源书信息里可解析出相关视频条目，阅读页直接跳转播放，支持关联列表与网格浏览 |
| **笔记本** | 网页端独立笔记页面，支持分区阅读与摘录（参数经 `NotebookRules` 校验） |
| **Web 前端扩展** | 新增探索、笔记本、内容搜索、书源编辑器与 DSH 助手页面 |
| **阅读媒体** | 阅读器内媒体播放与规则（`ReaderMediaController` / `ReaderMediaRules`） |

---

## 六、工程上做了什么

功能之外，这个分支花了相当力气在**「上游一动就能跟上」**上。没有这一层，下游分支活不过两次上游大改。

**单一事实源。**
`dsh/upstream.json` 锁定上游提交、Flutter 版本、Flutter engine revision、Maven 坐标、
运行时基线 APK 的 SHA-256。构建脚本、Gradle、CI 全部从这里读数，不允许各处硬编码。

**补丁可检查。**
宿主对 DSH 原生侧的改动以文本补丁形式维护（`dsh/patches/legado-native.patch`）。
`python dsh/update_native_patch.py --check` 可验证补丁与源码是否一致——补丁漂了立刻知道。

**运行时从官方发行版重打包，且校验哈希。**
`prepare_build.py` 下载固定基线的官方 APK，重打包出 rootfs 与 JNI，逐文件校验 SHA-256。
staging 先验、再完整暂存、逐文件原子替换、发布 manifest；复制或发布出错会回滚，
回滚也失败则保留恢复目录并报路径。

**三层产物校验。**
构建出的 APK 不只是「能装就行」，还要过三道：

| 校验 | 内容 |
| --- | --- |
| `verify_runtime.py` | rootfs 归档、补丁链、符号链接、原生扩展、源码版本 |
| `verify_flutter.py` | AOT `libapp.so`、完整 Flutter assets、拒绝重复 ZIP 条目与意外 ABI |
| `verify_reading_wire.py` | 直接读最终 DEX，校验 6 类 Gson DTO 的 34 个字段名 |

第三条尤其关键：R8 混淆可能把字段名改掉，而网页与宿主靠字段名互通。以 mapping 文件是否列出
字段作为依据并不可靠，所以这里直接读 DEX。

**七套 CI 统一。**
所有 Android 构建工作流共用 `.github/actions/prepare-dsh` 与 `verify-dsh`，固定 Python 3.11
与 Flutter 版本，先检查补丁与 Python 回归，再准备 AAR 与 runtime。缓存键包含相关源码与脚本；
命中缓存仍重新执行来源与内容校验。四条出包工作流在上传前对每个 APK 跑完三项校验，无 APK 直接失败。

**测试分层。**
`:dsh:testDebugUnitTest` 同时跑本地桥接测试与固定上游的 10 个便携运行时测试类（崩溃分类、
自动重启、DNS 诊断、安装提醒、启动诊断、已知良好配置计划、恢复门禁、启动失败状态），
直接引用 `third_party/dsh-go` 源码验证融合后的实现。

真机侧另有四个 instrument 测试：启动任务与快捷方式、阅读链路、悬浮框。阅读链路测试会在设备的
PRoot/Node 里加载**打包的真实 Cordis MCP 插件**，核对工具注册表，走完读取、补丁预览、写回、
陈旧指纹拒绝、原稿恢复全流程——不需要模型密钥，不调用付费模型。

---

## 七、边界与已知限制

写在这里，是为了不让人装完了才发现：

- **只有 `arm64-v8a`。** 32 位设备与 x86 模拟器跑不了 DSH 部分。
- **首次启动要解包运行时。** rootfs 压缩后 148 MB，解包后更大，请预留空间；解包期间请勿杀进程。
  重复安装请求会等同一次安装完成后分别回调，不会把「正在解包」报成成功。
- **AI 要自己配。** 模型 API key 由使用者自备，费用与数据去向由使用者自己承担。
- **安全模式不注入阅读工具。** 这是设计如此，不是缺陷；需要 AI 读写能力时用普通模式。
- **Android 8.0 兼容分支需单独验收。** 现有真机测试只证明实际跑过的设备上的行为。
- **本分支不提供预编译包。** 要 APK 就自己构建，签名密钥自己生成、自己备份——
  一旦丢失，已发布的旧版本无法覆盖升级。
- **与上游数据不互通。** 包名不同，两套独立数据，不能直接搬书库。
- **Windows 上无法验收 Linux 文件权限。** `0600` 这类语义必须在设备或 Linux 上验。

---

## 八、构建

### 环境准备

| 依赖 | 版本 / 说明 |
| --- | --- |
| JDK | 21 |
| Android SDK | compileSdk 36 |
| Python | 3.11+ |
| Flutter SDK | 3.47.9（须与 `dsh/upstream.json` 一致） |
| 其他 | `curl`、`npm` |

### 两步构建

```powershell
# 1. 校验并准备 DSH 运行时（首次会下载固定基线官方 APK 并重打包）
python dsh/prepare_build.py --flutter-sdk '<Flutter SDK 目录>'

# 2. 构建宿主
.\gradlew.bat :app:assembleAppDebug
```

必须先让准备脚本成功结束，再开始 Gradle 构建——宿主构建的第一步就是 `:dsh:verifyDshRuntime`。
Python 不在默认命令路径时，用 `-Pdsh.pythonExecutable=<python 路径>` 指定。

`prepare_build.py` 的完整参数（`--runtime-apk` / `--runtime-only` / `--force-runtime` /
`--engine-prefix` 等）与失败恢复行为见 [dsh/README.md](dsh/README.md)。

> 版本号依赖完整 Git 历史。浅克隆请先 `git fetch --unshallow`，
> 或显式传 `-PlegadoVersionCode=<已确认的版本号>`——无法计算时构建会明确失败，
> 避免生成一个版本号更低的包去覆盖。

### 若你要自行出正式包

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

**务必备份 keystore。** 丢了就再也无法覆盖升级旧版本，只能让用户卸载重装。

### 测试

```powershell
.\gradlew.bat :dsh:testDebugUnitTest :app:testAppDebugUnitTest `
  :modules:rhino:testDebugUnitTest :app:checkAppDebugDuplicateClasses
```

产物校验器的回归：

```powershell
python -m unittest discover -s dsh/tests -p "test_*.py" -v
```

---

## 九、与上游同步

```bash
git remote add upstream https://github.com/LegadoTeam/legado.git
git fetch upstream
git rebase upstream/master
```

rebase 后请务必重跑 `python dsh/update_native_patch.py --check`，确认原生补丁仍与源码一致。

---

## 十、许可证与声明

- 本项目主体沿用上游 **GNU GPL v3**，见 [LICENSE](LICENSE)。
- `third_party/dsh-go` 采用 **GNU AGPL v3**，见 [third_party/dsh-go/LICENSE](third_party/dsh-go/LICENSE)。
- 依据 GPLv3 第 13 条，本仓库作为与 AGPLv3 组件的结合作品，**整体按 AGPL-3.0 分发**。
  这意味着：如果你分发本项目的构建产物，须同时提供对应源码（即本仓库的对应提交），
  并保留 Legado 作者与 dsh-Go 作者的署名及许可证原文；**如果你的分发方式涉及通过网络对外
  提供服务**（本项目自带 Web 服务与 MCP 服务），服务的使用者也有权索取源码。
- 其余第三方组件许可见 `third_party/` 与 `app/src/main/assets/licenses/`。

本项目为社区分支，非官方发布，与 Legado 原作者、dsh-Go 作者均无隶属关系。

---

## 十一、致谢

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

以及：

> * [LegadoTeam/legado](https://github.com/LegadoTeam/legado) —— 上游阅读器
> * [ccch1mneyyy/dsh-Go](https://github.com/ccch1mneyyy/dsh-Go) —— DSH 手机端与运行时
