# Legado·DSH

这是 [Legado](https://github.com/LegadoTeam/legado)（Android 开源阅读器，GPL-3.0）的自用分支，仓库在 `jian-2582/legado-dsh`。我把 DeepSeek Harness（DSH）的 Flutter 界面和本地 Linux 运行时嵌进了阅读器，并在宿主侧暴露本地 MCP 服务，让模型可以直接读你正在看的章节、查书架、改正文、调书源。应用显示名 Legado·DSH（简中「阅读·DSH」、繁中「閱讀·DSH」），包名 `io.jian2582.legado`（release 变体 `io.jian2582.legado.releaseA`），可与官方版共存，书库、进度、设置完全独立。只支持 `arm64-v8a`，不提供预编译 APK，需自行编译。

## 为什么会有这个分支

最初只是我自己看长篇小说、修书源的时候嫌麻烦。上游的替换规则按整章跑，改一两章顺手，改几百上千章就得一章章点开看有没有误伤；想让大模型帮着润色错别字或者查前文伏笔，还得来回切应用复制粘贴。

这些功能上游不该收。要在手机本地跑代理，就得塞进一套 Flutter 引擎和一个压缩后 148 MB 的 Linux rootfs，还得动脚本引擎和网页端，许可证也因为引入 AGPL-3.0 组件跟着变。对只想安静看书的人来说没多少用处，包体却是实打实变大。所以留在自己的分支里，需要的人自取。

## DSH 是什么，怎么塞进阅读器的

DSH 是 DeepSeek Harness 的手机端实现，外面是 Flutter 写的界面，里面靠 PRoot 拉起一套本地 Linux 环境（Ubuntu 24.04 + Node 24 + DSH 运行时）。整套环境跑在手机本地，模型 API key 由你自己填，请求直接从设备发出去。

上游的 `dsh-Go` 本来是个独立 App。在这个分支里改成了宿主的一个模块：Flutter 界面直接从仓库内源码编成 AAR 让阅读器依赖，rootfs 打包进宿主 APK，首次启动时在设备上解包。省掉了跨应用跳转和进程保活，代价是安装包变大，首次启动得留足空间等它解完。

基线锁在 `dsh-Go 1.7.0`（上游提交 `198ecccd`）、Flutter `3.47.9`（engine revision `89c39edf`），运行时标识 `r15-dsh0.2.2-rc.1-node24.22.1-ubuntu24.04.5`。上游自带的 Deepy 和鲸娘也留着，会跟着状态做动画，打开「App 外显示」能浮在桌面。

## 融合之后能做什么

### 阅读上下文与本地 MCP 服务

在阅读页唤起助手时，宿主会把当前的结构化位置交给它：书名、作者、章节序号、章节标题、段内位置、目录总数、正文和来源。不用手动复制文本贴进对话框。网页阅读页有个「携带阅读位置」开关，关掉只传位置，不带正文。

宿主对外暴露一套本地 MCP 服务，默认路径 `/mcp`，鉴权走请求头 `X-Legado-Token`。鉴权默认开启，首次启动没有令牌时自动生成并保存一串随机值。也可以在设置里自定义，程序会去掉首尾空白，只接受可打印 ASCII 字符，输了非法字符直接拒掉，不会把已存的令牌盖坏。

去重后约 65 个工具，覆盖书架、章节、正文、搜索、书源、规则、改写、朗读、记录、视图十个域。书架和章节能查分组、看详情和统计、导入本地书、读单章或多章、改目录，还有 `legado_diff_chapters` 做章节差异对比；正文和搜索支持读正文、用 `patch_chapter` 单章或批量写回、`revert_chapter` 恢复原稿、段落统计与断行合并重排，以及全书检索、跨书搜索和索引管理；书源和规则侧可以增删改查、测可用性、`eval_js` 执行脚本、拉 HTTP 日志、管 Cookie、操作替换规则和订阅；其余涵盖批量改写扩写、TTS 朗读、书签笔记划线评论、`legado_snapshots` 快照与回滚，以及视图布局和设置。

串起来用，一个任务可以一口气做完：查书架，定位到第 412 章，全书搜某个错译词，批量替换，写回正文，再打个快照留底。整条链路在手机本地跑完，正文不出机器，除非你配了外部模型接口。

### 写回护栏

模型能直接改本地正文，出一次岔子就够让人血压升高。这部分是我最在意、也是踩过坑之后补得最严的一块。

读正文时顺手算一份内容指纹，写回必须带着原指纹进来。期间你手动改过稿、换过书源，或者上游更新了章节，指纹对不上就直接拒绝写入。这机制是吃过亏才加的：早先有一次模型拿着旧稿回来，把我中间手改的几段全盖掉了，连个提示都没有。

新稿落盘前还要过一遍生成式体检，不评判文笔，只拦明显写崩的：

| 检查项 | 拦截判据 |
| --- | --- |
| 字数骤降 | 原稿不少于 200 字，新稿字数少 25% 以上且净减少超过 200 字 |
| 末尾截断 | 原稿结尾是完整句子，新稿停在半句 |
| 相似度过低 | 原稿不少于 300 字，3-gram 相似度低于 30% |
| 模型复读 | 同一长行重复出现，或相邻两行完全相同 |
| 标签被吞 | EPUB 缓存正文的 XHTML 标签数腰斩，或 `<` 数量多于 `>` |

除了五条硬拦截，还有两条只提示不拦：字数涨 25% 以上（怀疑重复生成）、相似度高于 99.5%（这趟可能白跑）。阈值故意放得宽松，宁可漏拦，也不想把正常润色挡在门外；真要大改，传 `force` 参数绕过。相似度算采样 3-gram Jaccard，大章跳采，避免 `O(n*m)` 卡死手机。

草稿自动落盘，中途退出不丢。撤销重做按单次输入的粒度走，可以一步步退回去。

### 书源调试与脚本引擎

书源调试补全了工具链：直接在工具里执行任意 JS、检测书源可用性、拉 HTTP 日志、看运行时能力清单，改完源直接存回。

脚本引擎也动了刀。Rhino 升到 `1.7.14`，配了 `RhinoModernCompiler` 和 `RhinoAsyncRuntime`。书源现在能用 `let`、`const`、箭头函数、模板字符串、`Promise` 和 `await`，不用为兼容退回 ES5 硬绕。异步运行时加了挂起检测，某个 Promise 既没有活跃网络请求也没有定时器却一直悬着，会直接抛 `Promise is pending without an active request or timer`，不会静默卡死。

### 网页端双向同步

手机开起 Web 服务，电脑浏览器连上就能用。网页阅读页旁边挂着 DSH 助手，可以放侧栏，也能切全屏。

阅读位置、正文和工具回执走 `POST /dsh/reading-context` 双向同步。正文没变时可以省掉 `content` 字段少传流量；会话超过 30 秒没更新或手机端进程重启导致服务端丢了正文，响应里带 `needsContent: true`，网页下次心跳自动补发。页面卸载立即停心跳，迟到的响应不会把轮询拉起来，也不会误执行过期命令。截断长正文时避开有效 UTF-16 代理对，Emoji 不会从中间被劈成乱码。

### 两个 App 揉在一起的边角活

把两个独立应用缝进一个进程，麻烦全藏在系统交互的细节里，这些地方大多是被 Android 系统教训过之后一条条填平的。

桌面图标就是一例。阅读器原有 11 种入口图标，DSH 有 4 种，共用同一份系统配额。切换时必须先启用目标入口，再迁移快捷方式，旧入口留到收尾再关；迁移中途失败还得把目标入口状态回滚。最近对话的快捷方式只操作 `chat:` 前缀的条目，清空对话不会误删阅读入口，从阅读入口启动也不会覆盖已有对话。

网络配置全应用只认宿主的一份 `network_security_config.xml`，DSH 模块不再声明第二份，防止资源合并时静默覆盖。前台服务更麻烦：已停止的引擎偶尔还会收到过期的 `startForegroundService` 请求，现在依然先履行前台服务契约再退出，否则系统会把整个宿主杀掉。自动恢复或由 DSH 内部拉起的阅读 MCP 服务不弹通知和电池优化说明，免得挡住首次引导页，其他交互服务保留。安全模式下不注入任何阅读工具。

## DSH 之外改的几处

顺手修和加了几个自己用得上的，和 DSH 关系不大：

- **章节内容编辑**：单独拆出改稿界面，可视化改正文，草稿自动落盘，支持逐步撤回重做。旁边直接列出当前章节实际生效的净化规则，省得看着莫名被删的半句话去猜是哪条动的手。
- **内容搜索**：按本书、本章或指定章节区间定向搜索，并记住上次选的范围。
- **视频关联**：书源的书籍信息里能解析出相关视频条目，在阅读页直接跳转播放，支持列表和网格两种浏览。
- **笔记本**：网页端加了独立笔记页，支持分区阅读和摘录。
- **Web 前端页面**：除笔记本和 DSH 助手，还补了探索、内容搜索和书源编辑器。
- **阅读媒体**：补了阅读器内部的媒体播放和对应规则。

## 工程上做了什么

合进一个带原生运行时的子项目，最怕几个月后自己都搞不清哪行代码从哪来。为了跟上游同步时不至于翻车，构建和校验上花了不少力气。

外部依赖和版本坐标都收口在 `dsh/upstream.json`，锁死上游提交、Flutter 版本、engine revision、Maven 坐标和基线 APK 的 SHA-256，构建脚本、Gradle 和 CI 全从这一个文件读数。宿主对 DSH 原生侧的改动用文本补丁 `dsh/patches/legado-native.patch` 管着，跑 `python dsh/update_native_patch.py --check` 就能核对补丁和当前源码是否一致，谁改过源码忘了更新补丁，立刻抓出来。

运行时由 `prepare_build.py` 从固定的基线官方 APK 拉取并重打包出 rootfs 与 JNI，逐文件验 SHA-256。落盘流程分成验 staging、完整暂存、逐文件原子替换、发布 manifest 几步；复制或发布半路出错自动回滚，回滚也失败时把恢复目录原样留下并打印路径。

出包前拆成三层校验：`verify_runtime.py` 核对 rootfs 归档、补丁链、符号链接、原生扩展和源码版本；`verify_flutter.py` 校验 AOT 的 `libapp.so` 和完整 Flutter assets，拒掉重复 ZIP 条目和多余 ABI；`verify_reading_wire.py` 直接读最终 DEX，检查 6 类 Gson DTO 的 34 个字段名。加第三层是因为 R8 混淆偶尔会改字段名，而网页端和宿主靠字段名通信，只看 mapping 文件列没列出来并不可靠，干脆直接拆 DEX 验。

七套 Android CI 工作流共用 `.github/actions/prepare-dsh` 和 `verify-dsh`，锁死 Python 3.11 和 Flutter 版本，先跑补丁检查和 Python 回归，再准备 AAR 和 runtime。缓存键把相关源码和脚本都算进去，命中缓存也重跑来源与内容校验。四条出包工作流在上传前对每个 APK 跑完三项校验，没产出 APK 直接判失败。

测试分两层。单元测试跑 `:dsh:testDebugUnitTest`，除本地桥接逻辑，还直接引用 `third_party/dsh-go` 源码，把上游固定的 10 个便携运行时测试类一起跑掉，覆盖崩溃分类、自动重启、DNS 诊断、安装提醒、启动诊断、已知良好配置计划、恢复门禁和启动失败状态。真机侧有四个 instrument 测试，测启动任务与快捷方式、阅读链路和悬浮框；阅读链路测试直接在设备的 PRoot/Node 里加载打包进去的真实 Cordis MCP 插件，核对工具注册表，从读取、补丁预览、写回、陈旧指纹拒绝到原稿恢复走一圈，不需要模型密钥。

## 限制与已知问题

用之前先看清楚，都是现状，短期内没打算改：

- **仅支持 `arm64-v8a`**：32 位设备和 x86 模拟器跑不了 DSH，多架构 rootfs 暂时不在计划内。
- **首次启动解包占空间且耗时**：rootfs 压缩后 148 MB，解包后更大，装之前看一眼剩余空间，解包期间别强杀进程。重复触发安装请求会合并到同一次安装完成后分别回调，不会把「正在解包」误报成成功。
- **模型 API key 自备**：费用和数据去向自己承担，仓库里不含任何免费额度或中转服务。
- **安全模式不注入阅读工具**：有意为之，安全模式下只保底运行。
- **Android 8.0 兼容需单独验收**：现有真机测试只证明跑过的设备上没问题，老系统要用建议先测一遍。
- **不提供预编译 APK**：自行编译。签名密钥自己生成、自己备份，丢了之后旧版本无法覆盖升级。
- **与上游数据不互通**：包名不同，与官方版各存各的数据，不会自动迁移书架或阅读进度。
- **Windows 上验不了 Linux 文件权限**：`0600` 这类权限位在 Windows 宿主上测不出来，涉及权限校验必须在真机或 Linux 环境跑。

## 构建方法

需要 JDK 21、Android SDK（`compileSdk 36`）、Python 3.11+、Flutter SDK `3.47.9`、`curl`、`npm`。

版本号由 `git rev-list` 计数算出。浅克隆要先 `git fetch --unshallow`，或在 Gradle 参数里显式传 `-PlegadoVersionCode=<版本号>`。算不出来时构建直接失败，免得编出一个版本号偏低的包，盖不掉手机上已装的版本。

两步：

```bash
# 1. 下载基线官方 APK、重打包运行时，并从仓库源码构建 Flutter AAR
python dsh/prepare_build.py --flutter-sdk /path/to/flutter

# 2. 构建宿主
./gradlew :app:assembleAppDebug
```

准备脚本必须跑完，宿主构建第一步就是 `:dsh:verifyDshRuntime`，产物不齐过不去。想跳过重复重打包，可以用 `--runtime-only` 只准备运行时，或 `--force-runtime` 强制重建。

### 正式包与签名

`assembleAppRelease` 只在检测到 `RELEASE_STORE_FILE` 属性时启用签名，四项要一起给，走 `-P` 传入或写进 `~/.gradle/gradle.properties`（`local.properties` 不生效）：

```bash
./gradlew :app:assembleAppRelease \
  -PRELEASE_STORE_FILE=/path/to/keystore.jks \
  -PRELEASE_STORE_PASSWORD=****** \
  -PRELEASE_KEY_ALIAS=****** \
  -PRELEASE_KEY_PASSWORD=******
```

四项缺任何一项，出的是未签名包，装不上。**务必备份 keystore**，丢了之后已装的旧版本无法覆盖升级。

## 与上游同步

```bash
git fetch upstream
git rebase upstream/master
```

解完冲突后重跑 `python dsh/update_native_patch.py --check` 和 `:dsh:testDebugUnitTest`，确认原生侧补丁没漂移、桥接和运行时测试还能过。

## 许可证与声明

阅读器主体沿用上游 GPL-3.0，引入的 `third_party/dsh-go` 采用 AGPL-3.0。依据 GPLv3 第 13 条，本仓库作为与 AGPLv3 组件结合的作品，整体按 AGPL-3.0 分发。向外分发构建产物须同时提供对应源码，并保留原作者署名与许可证原文；本项目自带 Web 服务和 MCP 服务，若架在网络上对外提供服务，使用者同样有权索取对应源码。

本分支不是官方渠道，与 Legado 原作者、dsh-Go 作者均无任何隶属关系。

## 致谢

上游 [Legado](https://github.com/LegadoTeam/legado) 提供了阅读器本体，[dsh-Go](https://github.com/ccch1mneyyy/dsh-Go) 提供了代理运行时，这个分支只是把两者接了起来。也感谢这些库把地基垫平：

[jsoup](https://github.com/jhy/jsoup) · [JsoupXpath](https://github.com/zhegexiaohuozi/JsoupXpath) · [json-path](https://github.com/json-path/JsonPath) · [rhino-android](https://github.com/gedoor/rhino-android) · [okhttp](https://github.com/lysine-dev/okhttp) · [glide](https://github.com/bumptech/glide) · [nanohttpd](https://github.com/NanoHttpd/nanohttpd) · [bga-qrcode-zxing](https://github.com/bingoogolapple/BGAQRCode-Android) · [colorpicker](https://github.com/jaredrummler/ColorPicker) · [commons-text](https://github.com/apache/commons-text) · [markwon](https://github.com/noties/Markwon) · [hanlp](https://github.com/hankcs/HanLP) · [epublib](https://github.com/psiegman/epublib) · [LyricViewX](https://github.com/Moriafly/LyricViewX) · [rosemoe editor](https://github.com/Rosemoe/sora-editor)
