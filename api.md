# 阅读[API](/app/src/main/java/io/legado/app/api/controller)

## 对于[Web](/app/src/main/java/io/legado/app/web/)的配置

您需要先在设置中启用"Web 服务"。

> Web 服务默认监听手机网络接口，多数接口不提供身份认证，请仅在可信局域网中启用，使用后及时关闭。“访问令牌保护”默认开启，保护书源写入、搜索、调试、HTTP 日志和 MCP 接口；关闭后这些接口均可不带令牌访问，仅应在可信网络中使用。

保护开启时，旧 JSON 书源写入接口也必须通过 `X-Legado-Token` 提供令牌。搜索和调试 WebSocket 在 Upgrade 握手时使用 `Sec-WebSocket-Protocol: legado, legado.token.<令牌 UTF-8 字节的 base64url，无填充>`；固定协议必须位于第一项，服务端会在读取任何 WebSocket 帧前完成验证。浏览器同源状态不作为身份凭据；Web 页面中的令牌只保存在当前浏览器标签页会话中，关闭标签页或切换服务地址后需要重新输入。关闭访问令牌保护时，WebSocket 只需使用固定协议 `legado`。

## 使用

### Web

以下说明假设您的操作在本机进行，且开放端口为1234。  
如果您要从远程计算机访问[阅读]()，请将`127.0.0.1`替换成手机IP。

#### 网页发现页

在网页首页、书架或书源编辑器点击“发现”，也可打开 `/vue/index.html#/explore`。使用手机中启用了发现并配置了发现分类的书源，支持普通规则源、JS 单文件源、JS 动态分类和多级分类。网页不执行书源脚本，统一调用手机原有引擎。

以下 GET 接口遵循“Web 与 MCP 访问令牌保护”开关；开启时需要 `X-Legado-Token`。响应均为 `{isSuccess,errorMsg,data}`，并带 `Cache-Control: no-store`。

- `/getExploreSources`：仅返回可发现书源的 `bookSourceUrl/bookSourceName/bookSourceGroup`，不返回脚本或登录配置。
- `/getExploreKinds?sourceUrl=...`：返回原生发现分类树，保留 `children` 层级。
- `/exploreBooks?sourceUrl=...&url=...&page=1`：返回 `{books,page,hasMore,truncated}`；所有查询参数须 URL 编码，尤其是带 JS、请求选项的分类地址。`page` 默认为 1，范围 1–100000。单页最多返回 500 本，截断时 `truncated=true`。不假设书源有固定页大小，原始空页才令 `hasMore=false`。

发现接口最多同时执行两个请求，不排队，每次执行预算 45 秒；超限或失败通过 `isSuccess=false` 返回。网页切换来源、分类和离开页面时取消客户端旧请求，旧结果不会覆盖当前列表；服务端任务受执行预算约束。网页还会停止加载全重复页，单次列表最多展示 2000 本。

从发现页打开书籍时复用现有网页阅读流程；已有书架书籍保留阅读进度，新书返回时可确认是否留在书架。手机专用的 text/select/toggle/button 交互控件会提示回手机操作，网页不执行这些控件中的脚本。

#### 网页漫画、视频与音频阅读

网页阅读页按书籍类型自动选择文字、漫画、视频或音频，继续复用手机书源引擎和目录；不需要额外的网页书源。漫画提供长图、页码跳转、加载失败重试与断点恢复；视频提供浏览器播放器、选集、倍速、全屏与播放进度保存。音频提供播放/暂停、拖动进度、后退 15 秒/前进 30 秒、0.5–3 倍速、选集、可关闭的连续播放和断点恢复，倍速与连播开关保存在浏览器。漫画进度为从 0 开始的图片索引，音频和视频进度为毫秒，与手机原有进度单位一致。

- `GET /getReaderChapter?url=书籍地址&index=真实章节序号`：返回 `{isSuccess,errorMsg,data}`，其中 `data` 为 `{kind,index,title,isVolume,content?,images?,video?,audio?}`，`kind` 为 `text/manga/video/audio`。媒体卷节点只返回标题；`video` 或 `audio` 为 `{token,url,mime}`，未知 MIME 时为空字符串。
- `GET/HEAD /readerMedia?token=播放会话&src=媒体地址`：使用手机解析出的书源请求头、Cookie、代理与 DNS 设置请求媒体，支持 Range 与流式传输；HLS 清单中的相对资源地址会重写为手机代理地址。浏览器不会获得书源请求凭据。MP4/WebM 和 MP3/M4A/AAC/Ogg/WAV/FLAC 等普通音频使用浏览器原生播放，HLS/DASH 按需加载随 App 打包的播放器引擎。
- `POST /closeReaderMedia?token=播放会话`：离开或切换音视频时关闭会话及其活动媒体连接。

媒体接口沿用网页阅读接口的访问策略；媒体流还需要不可预测的会话令牌。最多同时解析两个章节、保留八个音视频会话及十二条媒体连接；会话空闲六小时后过期，重新加载本集即可恢复。音视频不做整段缓存，视频不自动连播；音频连播会跳过目录卷节点，并在浏览器限制自动播放时提示手动点击。切换浏览器标签页时音频会保存进度但不主动暂停（后台播放仍受浏览器和操作系统限制），漫画图片按需加载。浏览器可播放的编码、容器与 DRM 能力可能与手机原生播放器不同；受 DRM 保护或需要特定解码器的内容不保证支持。当前网页音频针对书源返回的单个 HTTP(S) 媒体地址（含 HLS/DASH）；手机本地音频文件和原生多段 JSON 拼接音频不在本次支持范围内。

#### 插入单个书源

请求BODY内容为`JSON`字符串，  
格式参考[这个文件](/app/src/main/java/io/legado/app/data/entities/BookSource.kt)

```
URL = http://127.0.0.1:1234/saveBookSource
Method = POST
```

#### 插入纯 JavaScript 单文件书源

请求 BODY 为纯 JavaScript 书源脚本文本，`Content-Type` 使用 `text/plain; charset=utf-8`，最大 1 MiB，并且必须提供正确的 `Content-Length`。HTTP 层会去除脚本文本首尾空白，应用随后复用编辑器的提取、校验和保存逻辑；等待其他保存和解析脚本各自最多 30 秒。

访问令牌保护开启时，请先在“设置 > 其他设置 > Web 与 MCP 访问令牌”中配置令牌，并通过 `X-Legado-Token` 请求头提供完全相同的值。令牌验证会在读取请求体之前完成。令牌不会进入应用备份，恢复或更换设备后需要重新配置。关闭保护后可省略令牌；使用明文 HTTP 时仍只能在可信网络中使用。

覆盖已有书源时会保留启用状态、发现开关、排序、权重、响应时间，以及脚本未声明时的原分组。书源有实质变化时会更新时间并回写脚本中的 `lastUpdateTime`；内容未变化时保留原时间。

接口按脚本声明的 `bookSourceUrl` 新建或覆盖。编辑已有脚本时可通过 `openedSourceUrl` 查询参数传入原书源 URL，以获得与应用内编辑器一致的改名和冲突检查语义。

```
URL = http://127.0.0.1:1234/saveJsSource?openedSourceUrl=原书源URL（可选）
Method = POST
Content-Type = text/plain; charset=utf-8
X-Legado-Token = 设置中配置的令牌（访问令牌保护开启时）
```

#### 插入多个书源or订阅源

请求BODY内容为`JSON`字符串，  
格式参考[这个文件](/app/src/main/java/io/legado/app/data/entities/BookSource.kt)，**为数组格式**。

```
URL = http://127.0.0.1:1234/saveBookSources
URL = http://127.0.0.1:1234/saveRssSources
Method = POST
```

#### 获取书源

```
URL = http://127.0.0.1:1234/getBookSource?url=xxx
URL = http://127.0.0.1:1234/getRssSource?url=xxx
Method = GET
``` 

#### 获取所有书源or订阅源

```
URL = http://127.0.0.1:1234/getBookSources
URL = http://127.0.0.1:1234/getRssSources
Method = GET
```

#### 删除多个书源or订阅源

请求BODY内容为`JSON`字符串，  
格式参考[这个文件](/app/src/main/java/io/legado/app/data/entities/BookSource.kt)，**为数组格式**。

```
URL = http://127.0.0.1:1234/deleteBookSources
URL = http://127.0.0.1:1234/deleteRssSources
Method = POST
```

#### 调试源

key为书源搜索关键词，tag为源链接

```
URL = ws://127.0.0.1:1235/bookSourceDebug
URL = ws://127.0.0.1:1235/rssSourceDebug
Message = { key: [String], tag: [String] }
```

#### HTTP 请求日志

HTTP 日志仅在设置中启用“记录 HTTP 日志”后写入内存，最多保留最近 50 条；请求和响应正文单次最多记录 8 KiB，
记录会在写入时脱敏认证信息、Cookie 和常见密钥字段。完整日志仍可能包含敏感业务数据，因此访问令牌保护开启时，
两个接口都要求通过 `X-Legado-Token` 提供访问令牌；关闭保护后也只应在可信局域网中使用。

```text
URL = http://127.0.0.1:1234/getHttpLogs?limit=50
URL = http://127.0.0.1:1234/getHttpLog?id=1
Method = GET
X-Legado-Token = 设置中配置的令牌（访问令牌保护开启时）
```

`getHttpLogs` 返回 `{ recording, logs }`，其中 `logs` 为摘要列表；`getHttpLog` 按 id 返回完整的已脱敏记录。

#### MCP 服务

应用可直接提供 Streamable HTTP MCP 服务，默认端口为 `1236`，端点为 `/mcp`。服务与 Web 服务相互独立，
并复用“Web 与 MCP 访问令牌”。访问令牌保护开启时，启动前必须先配置令牌，所有 MCP 请求都必须携带 `X-Legado-Token`；关闭保护后 MCP 可在未配置令牌时启动，请求也可省略该请求头。
无论是否开启令牌保护，服务都保留 SDK 的 Host 和 Origin 校验，只允许本机地址与设备当前局域网地址。服务只应在可信局域网中使用。
端点面向可设置自定义请求头的本地或桌面客户端，不提供浏览器跨域 CORS 预检。

通用 HTTP MCP 客户端可按以下字段配置：

```json
{
  "url": "http://<设备IP>:1236/mcp",
  "headers": {
    "X-Legado-Token": "设置中配置的令牌（关闭访问令牌保护时可省略）"
  }
}
```

书源开发工具包括 `save_source`、`debug_source`、`list_sources`、`get_source`、`delete_sources`、
`get_http_logs`、`get_http_log`、`set_http_log_recording`、`get_cookies`、`set_cookie`、
`clear_cookies`、`eval_js`、`check_source`、`js_runtime_capabilities` 和 `call_js_source_function`。
所有 MCP 工具会通过内嵌 DSH 的 `mcp__legado__*` 工具自动发现，无需在 DSH 单独配置工具清单。
`js_runtime_capabilities` 无 url 时报告现代模式能力上限；传 url 时报告书源 mainJs 标记对应的启用能力。
`call_js_source_function` 会加载所选书源的 mainJs 并调用顶层函数，`args` JSON 数组按函数声明顺序传参；
modern 源会等待 Promise/async 函数完成，并注入完整书源 `java.*` 扩展 API（同步/异步网络与流、crypto/protobuf、
隔离 KV 存储、字体解码与签名插件、图片哈希/OCR、DOM、日志/计时、模块管理及 modern Web API）。
内嵌 DSH 会自动发现这些 MCP 工具，无需单独登记；书源开发帮助可通过 `legado://help/jsHelp` 查询。
书源写入、删除、调试、日志开关、Cookie 持久层写入和清理、
脚本求值及批量校验均可能修改应用状态；`check_source` 会按当前应用配置更新书源分组、错误备注和响应时间。
校验期间若书源被删除或重新保存，该项会标记为未完成，旧校验结果不会覆盖新记录。
客户端取消 MCP 请求不会中止已经启动的应用内校验，可在应用的校验通知中手动停止。
书源全文、未脱敏 Cookie 与已脱敏 HTTP 日志仍可能包含敏感业务数据，请只向可信客户端开放服务。
`debug_source` 返回的调试输出不会脱敏，也可能包含请求参数、书源正文或其他敏感内容。
调试期间会发送 `notifications/message` 日志；请求 `_meta.progressToken` 时还会同步发送
`notifications/progress`。通知超时或客户端不支持通知不会影响最终的完整有界日志结果。
`check_source` 也会在每个书源得到明确结果后发送日志和可选进度通知，最终汇总仍以该次校验会话的结果快照为准。
`get_cookies` 返回持久层与会话层合并后的未脱敏 Cookie；`set_cookie` 只合并写入持久层，
同名会话 Cookie 在当前会话中仍优先；`clear_cookies` 会同时清理持久层、会话层和 WebView Cookie。
`eval_js` 可在应用书源环境执行任意 JavaScript，令牌等同于书源脚本执行权限；求值结果和 `java.log`
输出不会脱敏，也可能访问网络、Cookie、缓存及已绑定书源的数据。传入书源 URL 只绑定其运行时身份，
不会自动执行该书源的 `mainJs`。`call_js_source_function` 会实际执行所选书源的 `mainJs` 和函数逻辑；
其返回值和日志同样不会脱敏，也可能发起网络请求或读写该书源隔离存储，请仅开放给可信 DSH 会话。

服务还会将应用内置 Markdown 帮助文档作为只读 resources 暴露，URI 格式为 `legado://help/<文件名>`，
例如 `legado://help/jsHelp` 和 `legado://help/ruleHelp`。客户端可先列出 resources，再按 URI 读取；
返回内容使用 UTF-8 和 `text/markdown`，不会修改应用状态。

#### 获取替换规则

```
URL = http://127.0.0.1:1234/getReplaceRules
Method = GET
```

#### 替换规则管理

请求BODY内容为`JSON`字符串，  
替换规则参考[这个文件](/app/src/main/java/io/legado/app/data/entities/ReplaceRule.kt)。

##### 删除

```
URL = http://127.0.0.1:1234/deleteReplaceRule
Method = POST
Body = [ReplaceRule]
```
##### 插入

```
URL = http://127.0.0.1:1234/saveReplaceRule
Method = POST
Body = [ReplaceRule]
```

##### 测试

返回测试文本text替换结果

```
URL = http://127.0.0.1:1234/testReplaceRule
Method = POST
Body = { rule: [ReplaceRule], text: [String] }
```

#### 搜索在线书籍

若想获取对应的书籍的目录正文 请先**插入书籍**以启用缓存，如果试读后决定不添加到书籍，请**删除书籍**

```
URL = ws://127.0.0.1:1235/searchBook
Message = { key: [String] }
```

#### 插入书籍

请求BODY内容为`JSON`字符串，  
格式参考[这个文件](/app/src/main/java/io/legado/app/data/entities/Book.kt)。

```
URL = http://127.0.0.1:1234/saveBook
Method = POST
```

#### 删除书籍

```
URL = http://127.0.0.1:1234/deleteBook
Method = POST
```

#### 获取所有书籍

```
URL = http://127.0.0.1:1234/getBookshelf
Method = GET
```

获取APP内的所有书籍。

#### 获取书籍章节列表

```
URL = http://127.0.0.1:1234/getChapterList?url=xxx
Method = GET
```

获取指定图书的章节列表。

#### 获取书籍内容

```
URL = http://127.0.0.1:1234/getBookContent?url=xxx&index=1
Method = GET
```

获取指定图书的第`index`章节的文本内容。

#### 获取封面

```
URL = http://127.0.0.1:1234/cover?path=xxxxx
Method = GET
```

#### 获取用于正文搜索的缓存内容

网页阅读页通过工具栏“搜索”或 `Ctrl+F` / `⌘F` 打开正文搜索，支持全书、从当前位置向上/向下、正则、替换净化、结果跳转与上一处/下一处。
网络书籍与手机端一样只搜索已缓存章节，本地书籍读取本地正文，不触发书源下载。

```
URL = http://127.0.0.1:1234/getBookContentForSearch?url=书籍地址&indexes=0,1,2,3&replace=true
Method = GET
```

`url` 需 URL 编码；`indexes` 是 1–4 个不重复的非负真实章节序号（不是网页目录数组的下标）；`replace` 默认为 `true`，与网页展示的净化正文一致，设为 `false` 可搜索净化前的文字。
返回标准 `ReturnData`，`data` 为 `[{index, title, content?, error?}]`；没有 `content` 表示未缓存，有 `error` 表示该章读取失败或超过 100 万字符限制。单次仅处理一批，繁忙时最多等待 2 秒。前端逐段解码 HTML 并让出主线程；单个富文本段落超过 128000 字符时中止并提示整理正文，避免长时间占用页面。

网页按批顺序请求，可随时停止；正则使用 JavaScript Unicode 语法，在可终止的 Worker 中执行，每章匹配最多 2 秒。
最多保留 2000 条结果，每页显示 40 条，并提示未缓存、失败及达到上限的情况。正文变化或净化导致定位不确定时提示重新搜索，避免跳到重复段落中的错误位置。

#### 获取正文图片

```
URL = http://127.0.0.1:1234/image?url=${bookUrl}&path=${picUrl}&width=${width}
Method = GET
```

#### 保存书籍进度

请求BODY内容为`JSON`字符串，  
格式参考[这个文件](/app/src/main/java/io/legado/app/data/entities/BookProgress.kt)。

```
URL = http://127.0.0.1:1234/saveBookProgress
Method = POST
```

### [Content Provider](/app/src/main/java/io/legado/app/api/ReaderProvider.kt)


* 需声明`io.legado.READ_WRITE`权限
* `providerHost`为`包名.readerProvider`, 如`io.legado.app.release.readerProvider`,不同包的地址不同,防止冲突安装失败
* 以下出现的`providerHost`请自行替换

#### 插入单个书源or订阅源

创建`Key="json"`的`ContentValues`，内容为`JSON`字符串，  
格式参考[这个文件](/app/src/main/java/io/legado/app/data/entities/BookSource.kt)

```
URL = content://providerHost/bookSource/insert
URL = content://providerHost/rssSource/insert
Method = insert
```

#### 插入多个书源or订阅源

创建`Key="json"`的`ContentValues`，内容为`JSON`字符串，  
格式参考[这个文件](/app/src/main/java/io/legado/app/data/entities/BookSource.kt)，**为数组格式**。

```
URL = content://providerHost/bookSources/insert
URL = content://providerHost/rssSources/insert
Method = insert
```

#### 获取书源or订阅源

获取指定URL对应的书源信息。  
用`Cursor.getString(0)`取出返回结果。

```
URL = content://providerHost/bookSource/query?url=xxx
URL = content://providerHost/rssSource/query?url=xxx
Method = query
```

#### 获取所有书源or订阅源

获取APP内的所有订阅源。  
用`Cursor.getString(0)`取出返回结果。

```
URL = content://providerHost/bookSources/query
URL = content://providerHost/rssSources/query
Method = query
```

#### 删除多个书源or订阅源

创建`Key="json"`的`ContentValues`，内容为`JSON`字符串，  
格式参考[这个文件](/app/src/main/java/io/legado/app/data/entities/BookSource.kt)，**为数组格式**。

```
URL = content://providerHost/bookSources/delete
URL = content://providerHost/rssSources/delete
Method = delete
```

#### 插入书籍

创建`Key="json"`的`ContentValues`，内容为`JSON`字符串，  
格式参考[这个文件](/app/src/main/java/io/legado/app/data/entities/Book.kt)。

```
URL = content://providerHost/book/insert
Method = insert
```

#### 获取所有书籍

获取APP内的所有书籍。  
用`Cursor.getString(0)`取出返回结果。

```
URL = content://providerHost/books/query
Method = query
```

#### 获取书籍章节列表

获取指定图书的章节列表。   
用`Cursor.getString(0)`取出返回结果。

```
URL = content://providerHost/book/chapter/query?url=xxx
Method = query
```

#### 获取书籍内容

获取指定图书的第`index`章节的文本内容。     
用`Cursor.getString(0)`取出返回结果。

```
URL = content://providerHost/book/content/query?url=xxx&index=1
Method = query
```

#### 获取封面

```
URL = content://providerHost/book/cover/query?path=xxxx
Method = query
```


### 网页单书源搜索

`GET /searchSourceBooks?sourceUrl=<已保存书源的标识>&key=<书名或作者>&page=1`

- 与发现接口使用相同的 `X-Legado-Token` 鉴权，响应禁止缓存。
- `sourceUrl` 必须完整 URL 编码，仅搜索此书源，不读取全局搜索范围；传统规则与纯 JS 书源均走 Android 的 `WebBook.searchBookAwait`。
- `key` 去除首尾空格后不能为空，最多 512 个字符；`page` 默认为 1，范围 1 至 100000。
- 按用户明确选择的书源执行，即使该源未参加全局搜索或未开启发现；未保存、已删除或没有搜索能力的书源会返回错误。
- 成功的 `data` 为 `{books, page, hasMore, truncated, sourceName}`。每页去重后最多返回 500 本，`truncated` 表示本页被截断；空结果或最大页码结束翻页。
- 搜索结果保留原生规则变量并写入搜索缓存，只有点开阅读才加入书架；已有书籍继续原阅读进度。
- 服务端最多同时执行 2 个单源搜索，45 秒超时；网页提供取消等待、翻页去重与 2000 本展示上限。
- 网页入口位于书源列表的搜索图标、当前书源编辑页的“源内搜索”和发现页的“在此书源中搜索”。搜索使用手机中已保存的规则，编辑后请先保存。
- 阅读后返回“搜索结果”会保留关键词、已加载列表及滚动位置，搜索页返回发现时保留原分类与浏览位置。


### 网页笔记本（与手机书签共用数据）

- `GET /getNotebookNotes?url=<可选书籍URL>&query=<可选关键词>&offset=0&limit=40`：返回 `{items,total,offset,limit}`。`limit` 范围 1–100，`offset` 范围 0–1000000；关键词最多 200 字，按书名、作者、章节、摘录、批注进行字面搜索，`%`、`_` 不是通配符。
- `POST /saveNotebookNote`（JSON）：新增提交 `{bookUrl,chapterIndex,chapterPos,bookText,content}`，章节索引采用原生目录的 `index`，位置是 UTF-16 文本偏移；书籍和章节名称由服务端读取。更新提交 `{time,revision,bookText,content}`，所属书籍和位置保持不变。
- `POST /deleteNotebookNote`（JSON）：提交 `{time,revision}`。新增、修改返回完整笔记；删除成功返回 `true`，均沿用 `ReturnData` 响应结构。
- `items` 包含 `time,bookName,bookAuthor,chapterIndex,chapterPos,chapterName,bookText,content,bookUrl,revision`。书籍已从书架删除时 `bookUrl` 可为 `null`，笔记仍可查看和编辑。
- 摘录最多 20000 个 UTF-16 单元，批注最多 50000；两者不可同时为空白。编辑、删除必须带上读取时的 `revision`。手机或其他页面已经修改、删除时拒绝过期写入，网页保留当前草稿。
- 直接使用原生 `bookmarks` 表，无需数据库迁移或额外同步任务；手机在「我的 → 书签」及书籍「目录 → 书签」查看，长按可编辑。删除也会同步影响手机书签。
- 网页在书架、发现页提供「笔记本」入口；阅读页支持选文记笔记、本书笔记及当前位置批注。未提交草稿仅存在当前浏览器本地，按手机服务地址、书籍、笔记隔离，不作为手机已保存数据。
