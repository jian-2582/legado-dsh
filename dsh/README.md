# 阅读中的 DSH Go

阅读宿主依赖 `:dsh` Android library；Flutter 界面从项目内源码构建，不依赖项目外的临时工程。
`upstream.json` 固定上游提交、Flutter 引擎和 Maven 坐标。`third_party/dsh-go` 保留原始许可证和上游源码，宿主原生适配位于 `dsh/src/main`。
`python dsh/update_native_patch.py` 更新对应的文本补丁；`--check` 检查补丁是否与源码一致。

## 干净环境与 CI

Python 3.11+、curl、npm、JDK 21、Android SDK 和固定 Flutter SDK 就绪后，可一次准备宿主的构建产物：

```powershell
python dsh/prepare_build.py --flutter-sdk '你的 Flutter SDK 目录'
.\gradlew.bat :app:assembleAppDebug
```

脚本先构建固定 Maven AAR，再验证已有 runtime；缺失或来源信息过期时，从 `runtimeBase` 指定的官方发行 APK 重打包。基线下载必须匹配固定 SHA-256。也可用 `--runtime-apk <本地官方APK>`；`--runtime-only` 仅准备运行时。已有完整的补丁输入时，`--engine-prefix` 与 `--bridge-prefix` 必须成对提供，重打包仍检查输入哈希。相对参数路径按调用目录解析。

生成的 rootfs 归档和 JNI 库不进入源码仓库。准备器先验证 staging，再完整暂存、校验所有待替换文件并备份旧文件，最后逐文件原子替换并发布 manifest。复制或发布异常会回滚已发布的文件；回滚本身失败时保留恢复目录并报告路径。强制终止进程或断电后的完整性仍须重新校验。失败的重打包工作目录保留供检查。若完整性校验发现已安装产物损坏，用 `--force-runtime` 重建。开始 Gradle 构建前必须让准备器成功结束。

宿主 Gradle 构建会先执行 `:dsh:verifyDshRuntime`，核对固定源码、归档和 JNI 内容；校验结果按完整输入增量复用。Python 不在默认命令路径时，可用 `-Pdsh.pythonExecutable=<Python可执行文件>` 指定。

七套 Android 构建工作流共用 `.github/actions/prepare-dsh`，固定 Python 3.11 与 Flutter 版本、检查原生适配补丁与 Python 回归，并准备 AAR/runtime。缓存键包含相关源码与构建脚本；命中缓存仍重新执行来源和内容校验。远端 CI 的实际运行结果仍需单独验收。

## 构建 Flutter 界面

准备与 `upstream.json` 一致的 Flutter SDK、JDK 21 和 Android SDK。先生成 AAR，再构建宿主：

```powershell
$env:JAVA_HOME = '你的 JDK 21 目录'
$env:ANDROID_HOME = '你的 Android SDK 目录'
$env:PUB_HOSTED_URL = 'https://pub.dev'
python dsh/build_flutter.py --flutter-sdk '你的 Flutter SDK 目录'
.\gradlew.bat :app:assembleAppDebug
```

脚本在 `build/dsh-flutter-module` 创建可重建的 module 工程，调整生成工程的本地 package 路径，并用 `upstream.json` 中的 `flutterAndroidPackage` 生成 Flutter namespace 与 Maven group。
`dsh/flutter_host.py` 对生成 module 的图标状态应用宿主适配：阅读图标对应空的 DSH 选中项，四种 DSH 图标仍可直接选择；失败会回到实际状态。从原生阅读设置返回前台时重新查询共享图标，刷新与设置操作串行执行，迟到的刷新不会覆盖后续选择。原上游文件保持原样。宿主适配改变 Flutter 产物时，递增 `flutterMavenVersion` 的 `legado` 后缀，避免 Maven 缓存复用旧 AAR。
Flutter 使用 `io.legado.dsh.flutter`，原生适配使用 `io.github.ccch1mneyyy.dsh_app`，避免两个模块共用 namespace；宿主依赖从同一固定信息读取 group 和版本。
生成后的 Android 工程使用宿主固定的 Gradle wrapper 版本，以及 `flutter-gradle.properties` 中的构建设置，避免每次重新生成时退回另一套 Gradle。
AAR 发布初始化脚本从 SDK 模板生成到 module 目录，只发布 AAR 与源码包，不要求插件生成 Javadoc，也不修改 Flutter SDK。
`pub get --enforce-lockfile` 保留上游锁定的依赖版本。Flutter 引擎版本不匹配会明确失败。上游仅变更 CI、部署或测试工具且 Flutter 编译输入完全相同时，保留既有不可变 Maven 坐标；源码提交和 runtime 来源信息仍更新到新提交。

生成 module 后可运行宿主图标状态回归。默认准备会清理旧测试，仅保留宿主 `flutter_tests`；`--include-tests` 则先同步固定上游的完整测试和夹具，再叠加宿主回归，避免继续使用旧提交的测试。生成副本中的外部 Dart 测试辅助导入，以及 `File`/`Directory`、辅助读取函数和路径常量使用的仓库同级夹具，会映射回固定上游目录；内部测试导入、安全断言中的路径样本和上游源码保持原样：

Android 和鸿蒙的源码资源检查会映射回固定上游原生目录，包括图标资源目录常量；不会在 module 根目录创建 `android`，以免 Flutter 将它识别为可编辑宿主。

包含上游测试时，生成副本会在各 widget 分组注册测试前保存 Flutter 的 HTTP 隔离器，避免成员文件在 `main()` 中清空 override 后导致整个分组初始化失败；普通测试仍可访问本地 HTTP 服务，widget 测试保持 Flutter 默认的 400 响应。Windows 上生成副本还会为 SQLite 异步释放增加有界重试，避免文件句柄关闭前同步删除临时数据库；Linux 仍执行同一逻辑，超时则让测试明确失败。对应回归位于生成目录的 `test/host_upstream/`，不修改固定上游源码。

```powershell
python dsh/build_flutter.py --prepare-only --include-tests
cd build/dsh-flutter-module
flutter test --no-pub test/host/launcher_host_icon_test.dart
```

Maven 产物写入 `third_party/dsh-go/app/build/host/outputs/repo`，宿主默认从此目录解析。
可通过 `-Pdsh.flutterMavenRepo=...` 指定已有的同版本仓库。

不要在 `third_party/dsh-go/app` 原地运行依赖升级或把该独立 App 改成 module。不要将构建缓存、个人密钥或账户凭据加入源码。

## 宿主网络策略

合并应用统一使用阅读宿主的 `network_security_config.xml`。DSH library 不声明第二份同名配置，避免资源合并时静默覆盖；阅读书源、局域网远程连接与本机 DSH 服务均遵循宿主最终清单中的策略。

## 阅读工具连接

每次普通模式启动 DSH 引擎时，`LegadoMcpGuest` 调用宿主 `App.prepareReadingMcp()`，使用宿主实际 MCP 端口和鉴权策略。
默认鉴权启用；初次没有令牌时生成并保存随机令牌，然后启动阅读 MCP 服务。
自定义令牌会去除首尾空白，并仅接受可打印的 ASCII 字符，以兼容浏览器、Android 和 Node HTTP 请求头；无效输入不会覆盖已保存值。旧配置中的不可传输令牌保留原值，需在设置中修正，启动过程不会自动替换。
生成的 overlay 加载阅读桥接插件，从私有端点文件读取配置，再通过上游 `dsh-mcp-client` 的 `headers` 传入 `X-Legado-Token`；文件权限限制为所有者可读写。
安全模式不会注入阅读工具。阅读工具本身的权限仍由 DSH preset 和确认机制控制。
自动恢复或 DSH 启动的阅读 MCP 服务不弹出通知/电池权限说明，避免遮住引导页；通知关闭时仍可使用本地工具连接。
其他交互服务仍保留自己的首次权限说明机会。

网页阅读页通过 `POST /dsh/reading-context` 同步独立标签页的阅读位置、正文与工具回执。正文未变化时可省略 `content`；服务端丢失正文（例如会话 30 秒未更新或进程重启）后，在成功响应中返回 `needsContent: true`，网页下一次心跳重新发送正文。空正文也是有效内容。页面卸载时清理心跳；迟到的请求结果不会重新开启轮询或执行阅读命令。协议数据类保留 Gson 字段名，避免 Release 混淆破坏与网页的互通。 正文与文本字段仍按原有 UTF-16 长度上限限制，但截断点不会切开有效代理对，防止 Emoji 等补充平面字符被截成半个字符；浏览器与 Android 两端均有对应边界回归测试。

调试包和正式包的宿主身份从根构建配置生成，诊断和特权 helper 使用相同的构建身份。
调试包使用 Android 默认调试签名，不受正式签名配置影响。
版本号依赖完整 Git 历史；浅克隆请先执行 `git fetch --unshallow`。
源码归档可显式传入 `-PlegadoVersionCode=<已确认的版本号>`；无法计算时构建明确失败，避免生成低版本覆盖包。

## Linux 运行时构建

源码、Flutter AAR 和 Linux rootfs 都需要更新。当前 rootfs 使用 `upstream.json.runtimeBase` 固定的官方 APK 作为 Linux 系统基线，
重新应用当前上游的全部 Android 引擎补丁、bridge 源码及锁定 PDF 依赖，并更新到上游脚本固定的 PRoot 版本。
`assets/runtime/manifest.json` 记录实际运行时版本、哈希、上游提交、基线 APK 和重打包脚本来源。

以下命令可在 Windows 上重建，无需 WSL。输出目录必须尚不存在：

```powershell
python dsh/prepare_runtime.py --out build/dsh-runtime-inputs
python dsh/repack_runtime.py `
  --apk <upstream.json固定的官方arm64 APK路径> `
  --engine-prefix build/dsh-runtime-inputs/engine `
  --bridge-prefix build/dsh-runtime-inputs/bridge `
  --out build/dsh-runtime-staged
python dsh/verify_runtime.py `
  --assets build/dsh-runtime-staged/assets/runtime `
  --jni build/dsh-runtime-staged/jniLibs
```

`prepare_runtime.py` 从锁文件中的 npm 包恢复补丁输入，校验 SRI 后应用上游哈希链；不运行 npm 安装脚本。
生成的 engine 目录仅含补丁输入，不能当作完整可运行引擎或用于全量 Node 测试。
`repack_runtime.py` 保留已验证基线里的完整依赖、ELF、符号链接和 Unix 权限，不把 Windows npm shims 当成 Linux 可执行文件。
它拒绝 Node、Ubuntu、DSH、pnpm 版本或 DSH 锁文件变化；这些变化必须使用上游完整构建流程。

校验成功后，将 staging 的 `assets/runtime` 和 `jniLibs/arm64-v8a` 对应文件复制到 `dsh/src/main`，再构建宿主。
构建后的 APK 也要验证，以发现宿主合包或 strip 对原生文件的影响：

```powershell
python dsh/verify_runtime.py --apk app/build/outputs/apk/app/debug/app-app-debug.apk
```

完整 Linux 构建入口仍为 `third_party/dsh-go/runtime/build-runtime.sh`。
正式版 rootfs 中已修改的文件可能不属于新补丁链；不能用 `--record` 绕过输入哈希验证。

## 验证

```powershell
.\gradlew.bat :dsh:testDebugUnitTest :app:testAppDebugUnitTest :modules:rhino:testDebugUnitTest :app:checkAppDebugDuplicateClasses
```

`:dsh:testDebugUnitTest` 同时执行本地阅读桥接测试和固定上游的 10 个便携运行时测试类，覆盖崩溃分类、自动重启、DNS 诊断、安装提醒、启动诊断、已知良好配置计划、恢复门禁及启动失败状态。测试直接引用 `third_party/dsh-go` 的源码，并验证融合后的原生实现；不将依赖 Android 运行时、Linux 文件系统或独立应用清单的其他上游测试计入此套件。

运行上游 Node 集成测试时，`DSH_PREFIX` 和部分用例要求的 `DSH_TEST_PREFIX` 必须指向具有完整依赖和已校验补丁的引擎目录。
Windows 的文件模式语义不能代替 Android/Linux 上的 `0600` 权限验收。PRoot 启动、Flutter 页面、MCP 握手和阅读工具调用仍需要设备验证。

真机端到端测试（先安装匹配签名的 debug APK 与 androidTest APK）：

```powershell
adb -s <设备序列号> shell am instrument -w -r `
  -e class io.legado.app.dsh.DshLauncherTaskIntegrationTest,io.legado.app.dsh.DshShortcutIntegrationTest,io.legado.app.dsh.DshReadingIntegrationTest,io.legado.app.dsh.DshOverlayIntegrationTest `
  com.legado.app.debug.test/androidx.test.runner.AndroidJUnitRunner
```

测试使用随机 URL 的独立测试书，验证鉴权、正文读取、补丁预览、写回、陈旧指纹拒绝及原稿恢复，并检查打包运行时的安装、启动和阅读 overlay。
`packagedMcpPluginReadsPatchesRejectsStaleWritesAndReverts` 在设备的 PRoot/Node 中加载打包的真实 Cordis MCP 插件，
核对工具注册表，并通过插件执行相同的读写和恢复流程；不需要模型密钥，不调用付费模型。
用例自行确保运行时已安装，不依赖方法执行顺序；使用 shell 拉起 DSH 页面，避开部分 OEM 对测试进程后台启动 Activity 的拦截。
`DshReadingIntegrationTest` 还在最终应用资源中核对 DSH 服务的中英文启动与停止文案，避免宿主同名资源覆盖。
`DshOverlayIntegrationTest` 使用平台主题构造悬浮输入框和确认按钮，验证 AppCompat 主题、返回键、失效/未生效按钮的拒绝行为，以及自更新文件描述符的 close-on-exec 标志。
这些真机测试只证明实际运行设备上的行为；Android 8.0 兼容分支仍需对应系统设备或模拟器验收。
重复安装请求会等到同一次安装完成后分别回调，不将「正在解包」报告为成功。
安装阶段保留已有 rootfs 的用户目录；不要通过卸载、清数据或关闭鉴权来绕过集成失败。

桌面动态快捷方式由阅读与 DSH 共用配额：书架、继续阅读、朗读保留各自入口，
最近对话只更新 `chat:` 前缀的项目，并使用当前启用的宿主桌面入口。
阅读切换桌面图标时，先启用目标入口，再迁移阅读与 DSH 的动态、固定快捷方式，最后关闭旧入口；迁移限流或失败时恢复目标入口状态并保留旧入口。迁移仅更新所属启动组件，保留系统保存的图标、标签和完整 Intent 栈。
清空对话不清除阅读入口，阅读启动也不覆盖已有对话；按设备实际配额保留可容纳的最近对话。
`io.legado.app.dsh.DshShortcutIntegrationTest` 在真实 ShortcutManager 上验证两边发布、清空、配额及桌面图标往返切换，
结束时恢复原有最近对话。阅读与 DSH 的设置共用 `LauncherIconHelp` 的十一种入口；DSH 四种图标通过独立 alias 回到阅读欢迎入口，雾蓝资源使用 `dsh_ic_launcher` 避免被宿主默认图标覆盖。启动图标预览读取宿主实际资源；选择阅读图标时，DSH 四个选项均不勾选。默认入口仍有存活阅读任务时暂缓禁用，避免 Android 关闭原任务；保存的选择决定新快捷方式及 DSH 图标状态，原任务结束后在 Activity 生命周期事件中收敛旧入口。此期间桌面可能暂时显示两个入口。进程在切换中退出后，下次启动按保存的选择收敛多余入口。快捷方式从入口解析到发布全程使用同一个锁，避免旧入口被重新写回。

阅读 MCP 的端口或令牌变化后，服务在新端点启动成功时原子更新 `reading.endpoint.json`（权限 `0600`）。
`reading-client.mjs` 使用打包的上游 MCP 客户端和 Cordis 生命周期，只替换阅读连接，保持其他工具和对话运行。
它按路径轮询文件变化，以兼容 PRoot 下不同的 inotify 行为；父插件卸载时释放监听与子客户端。
`packagedMcpPluginTracksPortAndCredentialChanges` 用同一个真实客体客户端连续验证令牌轮换、端口迁移及鉴权开关，
并在结束后恢复原配置。客户端恢复验证只重试无副作用的读取，不重放写入。

可在具有完整依赖的已验证引擎目录上运行桥接生命周期回归：

```powershell
$env:DSH_ENGINE_PREFIX = '<完整引擎目录>'
node --test dsh/tests/reading-client.test.mjs
```

该测试使用运行时实际 Cordis，验证原子文件更新、异步卸载、命名空间独占、无效配置保护及监听释放；
另通过真实上游 MCP 客户端与本地协议服务器验证端口迁移、令牌轮换及鉴权关闭时移除旧请求头。

最终宿主 APK 同时校验 rootfs 和 Flutter 产物，避免只更新固定信息却混入旧 AAR：

```powershell
python dsh/verify_runtime.py --apk app/build/outputs/apk/app/debug/app-app-debug.apk
python dsh/verify_flutter.py --apk app/build/outputs/apk/app/debug/app-app-debug.apk
python dsh/verify_reading_wire.py --apk app/build/outputs/apk/app/release/app-app-release.apk
```

Flutter 校验比较固定 Maven AAR 的 AOT `libapp.so`、完整 Flutter assets 集合及其内容，并拒绝重复 ZIP 条目、缺失引擎和意外的 AOT ABI，防止旧资源混入。输出的 `flutterAbis` 是实际具备 Flutter AOT 的架构；`otherNativeAbis` 仅表示宿主另有原生库，不能据此认定对应架构支持 DSH。运行时校验覆盖归档、补丁、链接、原生扩展及源码版本。

阅读协议校验直接读取最终 APK 的标准 DEX 类和实例字段表，检查 6 类 Gson DTO 的 34 个字段名，拒绝类或字段被移除、改名、重复及无效 DEX 数据。R8 mapping 可能省略未改名字段，因此不以 mapping 是否列出字段作为通过依据。四条 APK 构建、发布工作流均在上传前，对收集的每个 APK 执行运行时、Flutter 和阅读协议三项校验；没有 APK 时直接失败。

产物校验器的回归测试：

```powershell
python -m unittest discover -s dsh/tests -p "test_*.py" -v
```

`DshLauncherTaskIntegrationTest` 验证默认入口切换后阅读任务仍存活、快捷方式跟随新入口，以及测试创建的任务结束后旧入口收敛。`DshReadingIntegrationTest` 还覆盖已停止引擎收到过期前台服务请求：拒绝启动引擎前仍履行 `startForegroundService` 的前台提升契约，避免系统终止整个宿主。 回归用例读取设备的前台启动超时与异常延迟，并等待完整窗口后再确认宿主存活，最低等待 45 秒。
