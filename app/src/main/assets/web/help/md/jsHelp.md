# js变量和函数
> 阅读使用 [HtmlUnit Core JS 5.3.0-legado.4](https://github.com/mgz0227/htmlunit-core-js/tree/3eb5071cdca4a357119d1063a53d5f2d47984ed2) 提供的 Rhino 兼容 JavaScript 引擎，以便于[调用Java类和方法](https://m.jb51.net/article/92138.htm)

> [JavaScript运行时](https://github.com/mgz0227/htmlunit-rhino-fork/blob/76460c0312bfd351df6f2bb11168102cdb54170a/rhino/src/main/java/org/mozilla/javascript/ScriptRuntime.java)懒加载导入的Java类和方法

|构造函数|函数|对象|调用类|简要说明|
|------|-----|------|----|------|
|JavaImporter|importClass importPackage| |[ImporterTopLevel](https://github.com/HtmlUnit/htmlunit-core-js/blob/master/src/main/java/org/htmlunit/corejs/javascript/ImporterTopLevel.java)|导入Java类到JavaScript|
||getClass|Packages java javax ...|[NativeJavaTopPackage](https://github.com/HtmlUnit/htmlunit-core-js/blob/master/src/main/java/org/htmlunit/corejs/javascript/NativeJavaTopPackage.java)|默认导入JavaScript中的Java类|
|JavaAdapter|||[JavaAdapter](https://github.com/HtmlUnit/htmlunit-core-js/blob/master/src/main/java/org/htmlunit/corejs/javascript/JavaAdapter.java)|继承Java类|

> 注意`java`变量指向已经被阅读修改，如果想要调用`java.*`下的包，请使用`Packages.java.*`

> 在书源规则中使用`@js` `<js>` `{{}}`可使用JavaScript调用阅读部分内置的类和方法

> 注意为了安全，阅读会屏蔽部分java类调用，见[RhinoClassShutter](https://github.com/LegadoTeam/legado/blob/master/modules/rhino/src/main/java/com/script/rhino/RhinoClassShutter.kt)　

> 不同的书源规则中支持的调用的Java类和方法可能有所不同

|变量名|调用类|
|------|-----|
|java|当前类|
|baseUrl|当前url,String  |
|result|上一步的结果|
|book|[书籍类](https://github.com/LegadoTeam/legado/blob/master/app/src/main/java/io/legado/app/data/entities/Book.kt)|
|rssArticle|[Article类](https://github.com/LegadoTeam/legado/blob/master/app/src/main/java/io/legado/app/data/entities/RssArticle.kt)|
|chapter|[章节类](https://github.com/LegadoTeam/legado/blob/master/app/src/main/java/io/legado/app/data/entities/BookChapter.kt)|
|source|[基础书源类](https://github.com/LegadoTeam/legado/blob/master/app/src/main/java/io/legado/app/data/entities/BaseSource.kt)|
|cookie|[cookie操作类](https://github.com/LegadoTeam/legado/blob/master/app/src/main/java/io/legado/app/help/http/CookieStore.kt)| 
|cache|[缓存操作类](https://github.com/LegadoTeam/legado/blob/master/app/src/main/java/io/legado/app/help/CacheManager.kt)|
|title|章节当前标题 String|
|src| 请求返回的源码|
|nextChapterUrl|下一章节url|
|isFromBookInfo|是否为详情页刷新|

## 当前类对象的可使用的部分方法
函数带有默认值的函数会自动重载，可以不填。  

### [RssJsExtensions](https://github.com/LegadoTeam/legado/blob/main/app/src/main/java/io/legado/app/ui/rss/read/RssJsExtensions.kt)独有函数
> 在订阅源`shouldOverrideUrlLoading`规则中使用  
> 被下方`SourceLoginJsExtensions`类包含，也能使用这些函数  
> 订阅添加跳转url拦截, js, 返回true拦截,js变量url,可以通过js打开url  
> url跳转拦截规则不能执行耗时操作

* 调用阅读搜索  
```js
* @param key 搜索关键词
* @param searchScope 搜索作用域，为空时调用所以书源搜索
//searchScope作用域,形式为`源名称::源地址`、或者`,`符号隔开的源分组名称
//在书源调用时可写为java.searchBook(key, source)，仅本书源进行搜索
java.searchBook(key: String, searchScope: String? = null)
```

* 添加书架  
```js
java.addBook(bookUrl: String)
```

* 打开源界面  
```js
* @param name 为"sort"打开订阅源分类界面、为"rss"打开订阅源正文界面、为"explore"打开书源发现界面、"search"打开书籍搜索界面、"login"打开源登录界面
* @param url 为传递到界面的链接，"sort"时为分类链接、"rss"时为正文链接、"explore"时为发现链接，"search"、"login"时该参数无意义
//特别说明，"sort"时url可以传序列化后的键值对用来打开多个分类界面
* @param title 为对应界面的标题，"search"时为搜索关键词，"login"时该参数无意义
* @param origin 打开指定源界面的源地址
java.open(name: String, url: String? = null, title: String? = null, origin: String? = null)
```

* 展示图片  
```js
java.showPhoto(src: String)
```

### [SourceLoginJsExtensions](https://github.com/LegadoTeam/legado/blob/main/app/src/main/java/io/legado/app/ui/login/SourceLoginJsExtensions.kt)独有函数
> 只在`登录界面按钮`被触发、`界面按钮的回调`事件、`发现按钮`函数、`图片链接click键`、`购买规则`中有效
```js
//用内置浏览器打开本地html
* @param url 指定网页的基础URL，解决本地网页跨越问题
* @param html 加载的内容
* @param preloadJs 预注入js，用法同订阅源预注入js规则
* @param config 界面配置，json字符串，
java.showBrowser(url: String, html: String, preloadJs: String? = null, config: String? = null)
//复制文本到剪贴板
java.copyText(text: String)
//实时更新登录界面用户信息，upLoginData(null)会全部重置为默认值
java.upLoginData(data: Map<String, String?>?)
//刷新登录界面
java.reLoginView(deltaUp: Boolean = false)
//刷新书籍详情页
java.refreshBookInfo()
//刷新书籍目录页
java.refreshBookToc()
//刷新书籍正文内容
java.refreshContent()
//清除tts源的缓存，仅限tts源的登录界面
java.clearTtsCache()
//刷新发现，仅限发现按钮
java.refreshExplore()
```

`config` 高度配置示例：

```js
// 固定为 600 像素高
java.showBrowser(url, html, null, JSON.stringify({dialogHeight: 600}))

// 初始占屏幕高度 45%，上滑可展开到 90%
java.showBrowser(url, html, null, JSON.stringify({
    heightPercentage: 0.45,
    expandedHeightPercentage: 0.9
}))
```

`expandedHeight` 和 `expandedHeightPercentage` 分别表示展开后的像素高度和屏幕高度比例。展开高度必须大于 `dialogHeight` 或 `heightPercentage` 计算出的折叠高度，否则继续使用固定高度模式。百分比与像素值同时提供时优先使用百分比。

[showBrowser](https://github.com/Luoyacheng/legado/wiki/java.showBrowser%E5%87%BD%E6%95%B0%E4%BB%8B%E7%BB%8D)函数介绍

### [AnalyzeUrl](https://github.com/LegadoTeam/legado/blob/master/app/src/main/java/io/legado/app/model/analyzeRule/AnalyzeUrl.kt) 部分函数
> js中通过java.调用,只在`登录检查JS`规则中有效
```js
initUrl() //重新解析url,可以用于登录检测js登录后重新解析url重新访问
getHeaderMap().putAll(source.getHeaderMap(true)) //重新设置登录头
getStrResponse( jsStr: String? = null, sourceRegex: String? = null) //返回访问结果,文本类型,书源内部重新登录后可调用此方法重新返回结果
getResponse(): Response //返回访问结果,网络朗读引擎采用的是这个,调用登录后在调用这方法可以重新访问,参考阿里云登录检测
```

### [AnalyzeRule](https://github.com/LegadoTeam/legado/blob/master/app/src/main/java/io/legado/app/model/analyzeRule/AnalyzeRule.kt) 部分函数
* 获取文本/文本列表
> `mContent` 待解析源代码，默认为当前页面  
> `isUrl` 链接标识，默认为`false`
```js
java.getString(ruleStr: String?, mContent: Any? = null, isUrl: Boolean = false)
java.getStringList(ruleStr: String?, mContent: Any? = null, isUrl: Boolean = false)
```
* 设置解析内容

```js
java.setContent(content: Any?, baseUrl: String? = null):
```

* 获取Element/Element列表

> 如果要改变解析源代码，请先使用`java.setContent`

```js
java.getElement(ruleStr: String)
java.getElements(ruleStr: String)
```

* 重新搜索书籍/重新获取目录url

> 只能在刷新目录之前使用,有些书源书籍地址和目录url会变

```js
java.reGetBook()
java.refreshTocUrl()
```
* 变量存取

```js
java.get(key)
java.put(key, value)
```

* 并发合并(single-flight)

> 同一书源、同一 name 的并发调用只执行一次 action，其他调用等待完成后跳过；action 失败时，后续调用可重新执行。timeoutMs 默认 15000，范围为 0 到 300000 毫秒。
> jsLib 中的函数如需访问 java/source/book 等执行对象，请使用 fn.bind(this) 绑定当前执行环境。

```js
java.singleFlight(name: String, action: Function, timeoutMs: Long = 15000)
```

* 互斥锁

> 同一书源、同一 name 的调用按顺序逐个执行，适合把读取、修改、写回组合成不可分割的操作；超时范围与 singleFlight 相同。

```js
java.lock(name: String, action: Function, timeoutMs: Long = 15000)
```

* 轮询计数器

> 返回同一书源、同一 name 的进程内非负递增序号，可用于多账号或多个地址轮流选择。计数器最多保留 4096 项，长期未使用的项目可能被回收并从 0 重新开始。

```js
java.tick(name: String): Int
```

### [js扩展类](https://github.com/LegadoTeam/legado/blob/master/app/src/main/java/io/legado/app/help/JsExtensions.kt) 部分函数

* 链接解析[JsURL](https://github.com/LegadoTeam/legado/blob/master/app/src/main/java/io/legado/app/utils/JsURL.kt)　
```js
java.toURL(url: String, baseUrl: String? = null): JsURL
```
* 获取SystemWebView User-Agent
```js
java.getWebViewUA(): String
```
* 网络请求
```js

java.ajax(urlStr, callTimeout: Int? = null): String

* 并发访问网络
* @param skipRateLimit 为true时不受源并发率限制
java.ajaxAll(urlList: Array<String>, skipRateLimit: Boolean = false): Array<StrResponse>

//ajaxTestAll会忽略网络访问错误，错误类型由callTime()获取，对应的错误码值（-1超过设定时间，-2超时，-3域名错误，-4连接被拒绝，-5连接被重置，-6SSL证书错误，-7其它错误），无错误时callTime()为响应时间
java.ajaxTestAll(urlList: Array<String>, timeout: Int, skipRateLimit: Boolean = false): Array<StrResponse>

java.connect(urlStr, header = null, callTimeout: Int? = null): StrResponse
//返回的StrResponse对象具有的方法 body() code() message() headers() raw() toString() callTime()

java.post(url: String, body: String, headers: Map<String, String> | JSON String, timeout: Int? = null): Connection.Response

java.get(url: String, headers: Map<String, String> | JSON String, timeout: Int? = null): Connection.Response

java.head(url: String, headers: Map<String, String> | JSON String, timeout: Int? = null): Connection.Response

* 使用webView访问网络
* @param html 直接用webView载入的html, 如果html为空直接访问url
* @param url html内如果有相对路径的资源不传入url访问不了
* @param js 用来取返回值的js语句, 没有就返回整个源代码
* @param cacheFirst 优先使用缓存,为true能提高访问速度
* @param delayTime 延迟执行js的时间
* @return 返回js获取的内容
java.webView(html: String?, url: String?, js: String?, cacheFirst: Boolean = false): String?

* 使用webView获取跳转url
java.webViewGetOverrideUrl(html: String?, url: String?, js: String?, overrideUrlRegex: String, cacheFirst: Boolean = false, delayTime: Long = 0): String?

* 使用webView获取资源url
java.webViewGetSource(html: String?, url: String?, js: String?, sourceRegex: String, cacheFirst: Boolean = false, delayTime: Long = 0): String?

* 使用内置浏览器打开链接，可用于获取验证码 手动验证网站防爬
* @param url 要打开的链接
* @param title 浏览器的标题
* @param html 本地html代码
java.startBrowser(url: String, title: String, html: String? = null)

* 使用内置浏览器打开链接，并等待网页结果 .body()获取网页内容
* @param refetchAfterSuccess 为false时获取最终展示界面的源码
java.startBrowserAwait(url: String, title: String, refetchAfterSuccess: Boolean = false, html: String? = null): StrResponse
```
* 调试
```js
java.log(msg)
java.logType(var)
```
* 获取用户输入的验证码
```js
java.getVerificationCode(imageUrl)
```
* 弹窗提示
```js
java.longToast(msg: Any?)
java.toast(msg: Any?)
```
* 获取用户阅读配置
```js
java.getReadBookConfig(): String
java.getReadBookConfigMap(): Map<String, Any>
```
* 获取用户主题配置
```js
java.getThemeConfig(): String
java.getThemeConfigMap(): Map<String, Any?>
```
* 获取用户主题模式
```js
* @return 0 跟随系统，1 亮色主题，2 暗色主题，3 墨水屏
fun getThemeMode(): String
```
* 从网络(由java.cacheFile实现)、本地读取JavaScript文件，导入上下文请手动`eval(String(...))`
```js
java.importScript(url)
//相对路径支持android/data/{package}/cache
java.importScript(relativePath)
java.importScript(absolutePath)
```
* 缓存网络文件
```js
获取
java.cacheFile(url)
java.cacheFile(url,saveTime)
执行内容
eval(String(java.cacheFile(url)))
使缓存失效
cache.delete(java.md5Encode16(url))
```
* 获取网络压缩文件里面指定路径的数据 *可替换Zip Rar 7Z
```js
java.get*StringContent(url: String, path: String): String

java.get*StringContent(url: String, path: String, charsetName: String): String

java.get*ByteArrayContent(url: String, path: String): ByteArray?

```
* URI编码
```js
java.encodeURI(str: String, enc: String = "UTF-8")
```
* base64
> flags参数可省略，默认Base64.NO_WRAP，查看[flags参数说明](https://blog.csdn.net/zcmain/article/details/97051870)　
```js
java.base64Decode(str: String)
java.base64Decode(str: String, charset: String)
java.base64DecodeToByteArray(str: String, flags: Int)
java.base64Encode(str: String, flags: Int)
```
* ByteArray
```js
Str转Bytes
java.strToBytes(str: String)
java.strToBytes(str: String, charset: String)
Bytes转Str
java.bytesToStr(bytes: ByteArray)
java.bytesToStr(bytes: ByteArray, charset: String)
```
* Hex
```js
HexString 解码为字节数组
java.hexDecodeToByteArray(hex: String)
hexString 解码为utf8String
java.hexDecodeToString(hex: String)
utf8 编码为hexString
java.hexEncodeToString(utf8: String)
```
* 标识id
```js
java.randomUUID()
java.androidId()
```
* 繁简转换
```js
将文本转换为简体
java.t2s(text: String): String
将文本转换为繁体
java.s2t(text: String): String
```
* 时间格式化
```js
java.timeFormatUTC(time: Long, format: String, sh: Int): String?
java.timeFormat(time: Long): String
```
* html格式化
```js
java.htmlFormat(str: String): String
java.htmlFormat(str: String, redirectUrl: String): String
```
第二个参数用于按当前页面地址补全正文 HTML 中 `<img>` 的相对地址。
* 文件
>  所有对于文件的读写删操作都是相对路径,只能操作阅读缓存/android/data/{package}/cache/内的文件
```js
//文件下载 url用于生成文件名，返回文件路径
java.downloadFile(url: String): String
//文件解压,zipPath为压缩文件路径，返回解压路径
java.unArchiveFile(zipPath: String): String
java.unzipFile(zipPath: String): String
java.unrarFile(zipPath: String): String
java.un7zFile(zipPath: String): String
//文件夹内所有文件读取
java.getTxtInFolder(path: String): String
//读取文本文件
java.readTxtFile(path: String): String
//删除文件
java.deleteFile(path: String): Boolean
```
* 批量正文
> 只能在书源正文页的 `contentBatch` 规则里调用,其它场景调用会抛错。
```js
//回存本批次内某一章的正文,第一个参数传本批数组里的章节对象
java.cacheContent(chapter: Object, content: String): Boolean
//也接受章节 url,但仅限该 url 在本批内唯一
java.cacheContent(chapterUrl: String, content: String): Boolean
```
`contentBatch` 规则执行时,阅读会额外注入两个变量:

| 变量 | 说明 |
| --- | --- |
| `chapters` | 本批次需要缓存的章节数组,每项含 `url`、`title`、`index` 等字段 |
| `result` | 同 `chapters`,与其它规则的 `result` 惯例保持一致 |

**优先传章节对象。** 目录允许多章共用同一 url(靠序号、标题或 tag 区分),
传 url 字符串必须在本批内唯一,有歧义时会直接报错,其中一章已回存也不例外。
重复 url 必须传章节对象才能精确对应。参数不接受数组下标等纯数字,避免和 `chapter.index` 混淆。

书源自行决定怎么取(合并成一次请求、并发拉取、按站点接口一次拿多章都可以),
每处理完一章就调用 `java.cacheContent` 回存,不必等整批结束。回存的正文会自动
套用书源的正文替换规则(`replaceRegex`),与单章下载保持一致。没有回存的章节
阅读会自动退回普通单章流程重新下载,因此单章失败不会影响同批其它章节。

`contentBatch` 支持裸 JavaScript、`<js>...</js>` 和 `@js:`。回存返回 `false` 表示替换后的正文为空白、正文在下载期间已被编辑或换源，或者该批次已结束；不会覆盖较新的正文。

批量下载在手动缓存和阅读时的自动预下载中都会启用。每批算一次书源并发率,
批内书源自己发出的请求仍各自受并发率限制。

```js
<js>
// 正文页 › 批量正文规则(contentBatch)示例
    for (var i = 0; i < chapters.length; i++) {
        var chapter = chapters[i];
        try {
            var html = java.ajax(chapter.url);
            java.cacheContent(chapter, 提取正文(html));
        } catch (e) {
            // 单章失败跳过,交给阅读退回单章下载
        }
    }
</js>
```

### [js加解密类](https://github.com/LegadoTeam/legado/blob/master/app/src/main/java/io/legado/app/help/JsEncodeUtils.kt) 部分函数

> 规则和 JavaScript 书源中可直接使用内置的 `CryptoJS`，例如 `CryptoJS.MD5("text").toString()`。

> 提供在JavaScript环境中快捷调用crypto算法的函数，由[hutool-crypto](https://www.hutool.cn/docs/#/crypto/概述)实现  
> 由于兼容性问题，hutool-crypto当前版本为5.8.22  

> 注意：如果输入的参数不是Utf8String 可先调用`java.hexDecodeToByteArray java.base64DecodeToByteArray`转成ByteArray
* 对称加密
> 输入参数key iv 支持ByteArray|**Utf8String**
```js
// 创建Cipher
java.createSymmetricCrypto(transformation, key, iv)
```
>解密加密参数 data支持ByteArray|Base64String|HexString|InputStream
```js
//解密为ByteArray String
cipher.decrypt(data)
cipher.decryptStr(data)
//加密为ByteArray Base64字符 HEX字符
cipher.encrypt(data)
cipher.encryptBase64(data)
cipher.encryptHex(data)
```
* 非对称加密
> 输入参数 key支持ByteArray|**Utf8String**
```js
//创建cipher
java.createAsymmetricCrypto(transformation)
//设置密钥
.setPublicKey(key)
.setPrivateKey(key)

```
> 解密加密参数 data支持ByteArray|Base64String|HexString|InputStream  
```js
//解密为ByteArray String
cipher.decrypt(data,  usePublicKey: Boolean? = true)
cipher.decryptStr(data, usePublicKey: Boolean? = true)
//加密为ByteArray Base64字符 HEX字符
cipher.encrypt(data,  usePublicKey: Boolean? = true)
cipher.encryptBase64(data,  usePublicKey: Boolean? = true)
cipher.encryptHex(data,  usePublicKey: Boolean? = true)
```
* 签名
> 输入参数 key 支持ByteArray|**Utf8String**
```js
//创建Sign
java.createSign(algorithm)
//设置密钥
.setPublicKey(key)
.setPrivateKey(key)
```
> 签名参数 data支持ByteArray|inputStream|String
```js
//签名输出 ByteArray HexString
sign.sign(data)
sign.signHex(data)
```
* 摘要
```js
java.digestHex(data: String, algorithm: String,): String?

java.digestBase64Str(data: String, algorithm: String,): String?
```
* md5
```js
java.md5Encode(str: String)
java.md5Encode16(str: String)
```
* HMac
```js
java.HMacHex(data: String, algorithm: String, key: String): String

java.HMacBase64(data: String, algorithm: String, key: String): String
```

## book对象的可用属性
### 属性
> 使用方法: 在js中或{{}}中使用book.属性的方式即可获取.如在正文内容后加上 ##{{book.name+"正文卷"+title}} 可以净化 书名+正文卷+章节名称（如 我是大明星正文卷第二章我爸是豪门总裁） 这一类的字符.
```js
bookUrl // 详情页Url(本地书源存储完整文件路径)
tocUrl // 目录页Url (toc=table of Contents)
origin // 书源URL(默认BookType.local)
originName //书源名称 or 本地书籍文件名
name // 书籍名称(书源获取)
author // 作者名称(书源获取)
kind // 分类信息(书源获取)
customTag // 分类信息(用户修改)
coverUrl // 封面Url(书源获取)
customCoverUrl // 封面Url(用户修改)
persistedCoverUrl // 保存到本地的网络封面
intro // 简介内容(书源获取)
customIntro // 简介内容(用户修改)
charset // 自定义字符集名称(仅适用于本地书籍)
type // 0:text 1:audio
group // 自定义分组索引号
latestChapterTitle // 最新章节标题
latestChapterTime // 最新章节标题更新时间
lastCheckTime // 最近一次更新书籍信息的时间
lastCheckCount // 最近一次发现新章节的数量
totalChapterNum // 书籍目录总数
durChapterTitle // 当前章节名称
durChapterIndex // 当前章节索引
durChapterPos // 当前阅读的进度(首行字符的索引位置)
durChapterTime // 最近一次阅读书籍的时间(打开正文的时间)
canUpdate // 刷新书架时更新书籍信息
order // 手动排序
originOrder //书源排序
variable // 自定义书籍变量信息(用于书源规则检索书籍信息)
 ```
## book对象的部分可用函数
 * 自定义书籍变量存取
```js
book.putVariable(key: String, variable: String?)
book.getVariable(key: String): String?
```

## chapter对象的部分可用属性
> 使用方法: 在js中或{{}}中使用chapter.属性的方式即可获取.如在正文内容后加上 ##{{chapter.title+chapter.index}} 可以净化 章节标题+序号(如 第二章 天仙下凡2) 这一类的字符.
 ```js
 url // 章节地址
 title // 章节标题
 baseUrl //用来拼接相对url
 bookUrl // 书籍地址
 index // 章节序号
 resourceUrl // 音频真实URL
 tag //
 start // 章节起始位置
 end // 章节终止位置
 variable //变量
 ```
 ## chapter对象的部分可用函数
 * 自定义章节变量存取
```js
chapter.putVariable(key: String, variable: String?)
chapter.getVariable(key: String): String?
//在函数回调或登录界面等地方调用，chapter自身不会进行保存，需要调用chapter.update()
```
 * 章节信息存储
```js
 chapter.putLyric(value: String?) // 存储音频章节歌词
 chapter.putImgUrl(value: String?) // 存储章节图标链接，比如标题上的段评图标链接
 ```
 
## source对象的部分可用函数
* 获取书源url
```js
source.getKey()
```
* 书源变量存取
```js
source.putVariable(variable: String?)
source.getVariable()
```
* 自定义书源变量存取
```js
source.put(key: String, variable: String?)
source.get(key: String): String?
```
* 登录头操作
```js
获取登录头
source.getLoginHeader()
获取登录头某一键值
source.getLoginHeaderMap().get(key: String)
保存登录头
source.putLoginHeader(header: String)
清除登录头
source.removeLoginHeader()
```
* 用户登录信息操作
> 使用`登录UI`规则，并成功登录，阅读自动加密保存登录UI规则中除type为button的信息
```js
login函数获取登录信息
source.getLoginInfo()
login函数获取登录信息键值
source.getLoginInfoMap().get(key: String)
清除登录信息
source.removeLoginInfo()
login函数存放登录信息，  
在登录界面时请调用java.upLoginData
source.putLoginInfo()
```
* 书源缓存刷新
```js
刷新发现
source.refreshExplore()
刷新jslib
source.refreshJSLib()
```
## cookie对象的部分可用函数
```js
获取全部cookie
cookie.getCookie(url: String)
获取cookie某一键值
cookie.getKey(url: String, key: String)
设置cookie
cookie.setCookie(url: String, cookie: String)
替换cookie
cookie.replaceCookie(url: String, cookie: String)
删除cookie
cookie.removeCookie(url: String)
设置内置浏览器cookie
cookie.setWebCookie(url: String, cookie: String)
```

## cache对象的部分可用函数
> saveTime单位:秒，可省略  
> 保存至数据库和缓存文件(50M)，保存的内容较大时请使用`getFile putFile`
```js
保存,saveTime为0时无过期时间
cache.put(key: String, value: String, saveTime: Int = 0)
读取数据库,onlyDisk为true时只从磁盘读取
cache.get(key: String, onlyDisk: Boolean = false): String?
删除
cache.delete(key: String)
缓存文件内容
cache.putFile(key: String, value: String, saveTime: Int)
读取文件内容
cache.getFile(key: String): String?
保存到内存
cache.putMemory(key: String, value: Any)
读取内存
cache.getFromMemory(key: String): Any?
删除内存
cache.deleteMemory(key: String)
```

## 跳转外部链接/应用函数
```js
// 跳转外部链接，传入http链接或者scheme跳转到浏览器或其他应用
// 指定mimeType，可以跳转指定类型应用，例如（video/*）
// legado:// 或 yuedu:// 导入链接会直接打开应用内导入确认页
java.openUrl(url: String, mimeType: String = null)
```
## 视频播放器函数
```js
* @param url 视频播放链接
* @param title 视频的标题
* 省略 isFloat 时使用视频设置中的默认值
java.openVideoPlayer(url: String, title: String)
* @param isFloat 是否悬浮窗打开
java.openVideoPlayer(url: String, title: String, isFloat: Boolean)
```

<!-- js-source-guide:start -->
## JavaScript 单文件书源

JavaScript 单文件书源使用一个完整的 `.js` 文件描述书源。它不使用 `ruleSearch`、
`ruleBookInfo`、`ruleToc` 等声明式规则，而是由固定名称的函数返回搜索、详情、目录和正文数据。

### 文件结构

新脚本顶层必须声明一个名为 `config` 的配置对象和 `search` 函数。文本、音频、图片与视频源
还必须声明 `getChapters`、`getContent`；文件源（`bookSourceType: 3`）必须声明
`getBookInfo` 并返回 `downloadUrls`，可以省略目录与正文函数。`explore` 和 `login` 按需声明。

保存或导入时，应用会先在不含 `java`、`source`、`sourceApi` 等运行时绑定的安全作用域中执行脚本，
提取 `config` 并检查函数。网络请求、数据库访问和其他运行时代码必须写在函数内部，
不要在顶层直接调用。

<!-- js-source-example:start -->
```js
var config = {
    bookSourceUrl: "https://example.com",
    bookSourceName: "示例 JS 书源",
    bookSourceType: 0,
    bookSourceGroup: "",
    bookSourceComment: "JavaScript 单文件书源示例",
    loginUi: [
        { name: "账号", type: "text" },
        { name: "密码", type: "password" }
    ],
    exploreUrl: [
        { title: "分类", url: "https://example.com/list" }
    ],
    lastUpdateTime: 0
};

function login() {
    var loginInfo = JSON.parse(source.getLoginInfo() || "{}");
    // 发起登录请求，失败时可 throw "错误信息"。
}

function search(key, page) {
    var html = java.ajax(config.bookSourceUrl + "/search?q=" + encodeURIComponent(key) + "&p=" + page);
    return [];
}

function explore(url, page) {
    var html = java.ajax(url + "?page=" + page);
    return [];
}

function getBookInfo(book) {
    return {
        intro: "",
        tocUrl: book.bookUrl
    };
}

function getChapters(book) {
    return [];
}

function getContent(chapter, book, nextChapterUrl) {
    var html = java.ajax(chapter.url);
    return java.htmlFormat(String(html || ""), chapter.url);
}
```
<!-- js-source-example:end -->

`bookSourceUrl` 和 `bookSourceName` 不能为空。配置中的 `mainJs`、`ruleSearch`、
`ruleExplore`、`ruleBookInfo`、`ruleToc`、`ruleContent` 和 `ruleReview` 会被移除，
不要在单文件书源中配置这些字段。

### config、source 与 sourceApi

- `config` 是脚本声明的普通配置对象，例如读取 `config.bookSourceUrl`。
- `source` 是数据库中的运行时书源对象，用于读取登录信息、登录请求头和持久化书源变量。
- `sourceApi` 是 `source` 的兼容别名，供旧版脚本继续使用。

新脚本不要再声明同名 `source` 配置对象，否则会覆盖运行时 `source` 绑定。旧版脚本的
`var source = {...}` 仍可导入、保存和运行，并可继续通过 `sourceApi.getLoginInfo()` 等方法
访问书源实体。脚本同时声明完整的 `config` 与旧版 `source` 配置时，导入以 `config` 为准；
无关或未定义的 `config` 不影响旧版 `source` 导入。

### config 常用字段

|字段|说明|
|---|---|
|`bookSourceUrl`|必填，书源唯一标识|
|`bookSourceName`|必填，书源名称|
|`bookSourceType`|`0` 文本、`1` 音频、`2` 图片、`3` 下载站、`4` 视频|
|`bookSourceGroup`|书源分组|
|`bookSourceComment`|书源说明|
|`lastUpdateTime`|更新时间戳，发布新版本时应增大|
|`header`|请求头 JSON 字符串|
|`enabledCookieJar`|是否自动保存请求 Cookie|
|`concurrentRate`|并发限制|
|`jsLib`|公共 JavaScript 库文本|
|`exploreUrl`|发现分类，支持 JSON 数组，或“名称::url”文本（换行或 `&&` 分隔）；与 `explore` 函数配对|
|`loginUrl`|WebView 登录地址|
|`loginUi`|旧版表单登录配置，与 `login` 函数配对；动态登录界面不要填写此字段|

`bookSourceType` 的 `0` 到 `4` 是书源类型，不等于返回书籍对象中的 `type`。
搜索结果和详情返回值里的 `type` 使用 `BookType` 位值：视频 `4`、文本 `8`、
音频 `32`、图片 `64`、下载服务 `128`，也可以组合合法位值。

### 函数契约

|函数|要求|返回值|
|---|---|---|
|`search(key, page)`|必选，页码从 `1` 开始|书籍数组|
|`explore(url, page)`|`exploreUrl` 非空时必选；`url` 原样传入，不替换 `{{page}}`，翻页由脚本使用 `page` 处理|与搜索相同的书籍数组|
|`getBookInfo(book)`|文件源必选，其他类型可选|详情字段对象|
|`getChapters(book)`|非文件源必选|非空章节数组|
|`getContent(chapter, book, nextChapterUrl)`|非文件源必选|非空正文字符串|
|`getContentBatch(chapters, book)`|可选，与 `config.maxBatchSize` 成对声明|返回值忽略，正文用 `java.cacheContent` 回存|
|`login()`|`loginUi` 非空时必选|返回值不限，失败时可 `throw`|
|`loginUi(state)`|动态登录界面，与 `loginAction` 成对声明|`{rows:[...]}`|
|`loginAction(action, state, form)`|动态登录界面，与 `loginUi` 成对声明|命令对象或空值|

返回值可以直接返回原生对象或数组，也可以返回 `JSON.stringify(...)` 生成的字符串。
原生对象或数组会由引擎自动转换为 JSON，字符串则直接交给解析器。

#### 登录

登录支持三种互斥的界面形态：

- WebView 登录：`config.loginUrl` 填登录页地址，手动登录产生的 Cookie 会供后续请求使用。
- 旧版表单登录：`config.loginUi` 填行数组，并实现顶层 `login()`。
- 动态登录界面：顶层实现 `loginUi(state)` 和 `loginAction(action, state, form)`，适合短信验证码、多步骤和动态字段。保存时会自动写入 v2 标记，不能同时填写 `config.loginUi`。

```js
function loginUi(state) {
    if (!state.step) {
        return { rows: [
            { key: "phone", name: "手机号", type: "text", hint: "11 位手机号" },
            { name: "发送验证码", type: "button", action: "sendCode", countdown: 60 }
        ] };
    }
    return { rows: [
        { name: "验证码已发送至 " + state.phone, type: "label" },
        { key: "code", name: "验证码", type: "text" },
        { key: "line", name: "线路", type: "select", options: ["主线路", "备用线路"] },
        { key: "remember", name: "记住登录", type: "toggle", value: "true" },
        { name: "登录", type: "button", action: "verify" }
    ] };
}

function loginAction(action, state, form) {
    if (action === "sendCode") {
        if (!form.phone) return { error: { phone: "请输入手机号" } };
        java.ajax(config.bookSourceUrl + "/sms?phone=" + encodeURIComponent(form.phone));
        return { state: { step: "code", phone: form.phone } };
    }
    if (action === "verify") {
        var result = JSON.parse(java.ajax(
            config.bookSourceUrl + "/verify?code=" + encodeURIComponent(form.code)
        ));
        if (!result.ok) return { error: { code: result.message || "验证码错误" } };
        source.putLoginHeader(JSON.stringify({ Authorization: "Bearer " + result.token }));
        return { login: { phone: state.phone }, close: true };
    }
}
```

`state` 由当前弹窗持有，关闭后丢弃；只有返回 `state` 才会重新渲染。带 `key` 的输入行会进入 `form`，回填顺序是行内 `value`、本次弹窗输入、已保存登录信息。支持的行类型如下：

|`type`|必要字段|说明|
|---|---|---|
|`text`、`password`|`key`、`name`|文本或密码输入，可加 `hint`、`value`|
|`label`|`name`|只读提示文字|
|`select`|`key`、`name`、`options`|单选，值为选项字符串|
|`toggle`|`key`、`name`|开关，值为字符串 `"true"`/`"false"`；可加 `value`、`action`|
|`button`|`name`、`action`|派发动作，可加 `countdown` 秒数|

`loginAction` 可以返回以下命令；未知键会被忽略并写入日志，非法命令对象会提示错误：

|命令|行为|
|---|---|
|`state` 对象|替换状态并重新渲染|
|`error` 对象|按字段 `key` 显示错误；找不到字段时以提示消息显示|
|`login` 对象|加密保存登录信息，重新打开时按 `key` 回填|
|`close: true`|关闭登录界面|

返回空值表示动作只执行脚本副作用。认证请求头仍使用 `source.putLoginHeader(json)` 保存；工具栏“清除登录信息”会同时删除登录信息和登录头。

#### search 与 explore

每条结果必须包含非空 `name` 和 `bookUrl`，缺少这些字段的条目会被跳过。常用可选字段有
`author`、`kind`、`coverUrl`、`intro`、`wordCount`、`latestChapterTitle`、`tocUrl` 和
`type`。`origin`、`originName`、`originOrder` 由应用写入，脚本返回的同名值不会生效。
`bookUrl` 不会自动补全相对地址，建议直接返回绝对地址。

`exploreUrl` 可直接写数组，也可使用书源原有的文本格式。数组中的每项必须具有非空
`title`；空数组会被视为未配置发现，不要求实现 `explore`。

#### getBookInfo

非文件源未声明 `getBookInfo`，或者函数返回 `null`、`undefined` 时，会继续使用搜索阶段的字段。
文件源必须声明该函数并返回非空 `downloadUrls`。
允许覆盖 `name`、`author`、`intro`、`coverUrl`、`kind`、`wordCount`、
`latestChapterTitle`、`tocUrl`、`variable`、`type` 和 `downloadUrls`，其他字段会被忽略。
部分调用场景不允许通过详情重新命名书籍，此时 `name` 不会覆盖。非文件源的 `tocUrl`
最终仍为空时会使用 `bookUrl`。`downloadUrls` 必须是字符串数组，相对地址会按
`book.bookUrl` 补全；文件源详情页会据此显示下载列表并将选中的文件导入为本地书。

`variable` 支持普通对象或 JSON 字符串，内容应为字符串键值：

```js
function getBookInfo(book) {
    return {
        tocUrl: book.bookUrl + "/chapters",
        variable: { token: "abc", categoryId: "12" }
    };
}
```

#### getChapters

每个章节必须包含非空 `title` 和 `url`，无效条目会被跳过；最终没有有效章节时视为目录失败。
相对章节地址会以 `book.tocUrl` 为基准补全。常用可选字段有 `isVolume`、`isVip`、
`isPay`、`resourceUrl`、`tag` 和 `wordCount`。

卷名行推荐设置 `isVolume: true`，并令 `url` 与 `title` 完全相同。应用不会为这种行补全
URL，打开时作为空正文的卷名分隔页显示，不调用 `getContent`。

#### getContent

当前正文函数包含三个参数：

```js
function getContent(chapter, book, nextChapterUrl) {
    var html = java.ajax(chapter.url);
    return java.htmlFormat(String(html || ""), chapter.url);
}
```

`nextChapterUrl` 是下一章地址，末章可能为 `null`。返回值必须是非空字符串。
应用不会自动把任意网页 HTML 转换成正文，需要时应由脚本提取正文节点，或显式调用
`java.htmlFormat`；第二个参数用于按当前页面地址补全正文中的相对图片链接。

#### getContentBatch

可选的批量正文函数,和 `config.maxBatchSize` 成对声明:只写其中一个会在导入/保存时报错。
`maxBatchSize` 是每批最多的章节数,必须是大于 1 的整数,上限 50;不启用批量时删除该字段。

```js
const config = {
    bookSourceName: "示例源",
    bookSourceUrl: "https://example.com",
    maxBatchSize: 10
};

function getContentBatch(chapters, book) {
    // 站点支持一次取多章时,整批只发一次请求
    var urls = chapters.map(function (c) { return c.url; });
    var list = JSON.parse(java.post(
        config.bookSourceUrl + "/api/contents",
        JSON.stringify({ urls: urls }),
        { "Content-Type": "application/json" }
    ).body());
    list.forEach(function (item, i) {
        // 优先传章节对象,重复 url 的目录只有对象能精确对应
        java.cacheContent(chapters[i], item.content);
    });
}
```

`chapters` 是本批需要缓存的章节数组,每项含 `url`、`title`、`index` 等字段。
函数返回值会被忽略,正文一律通过 `java.cacheContent(chapter, content)` 回存,
每回存一章即刻写入缓存,不必等整批结束。第一个参数也接受 url 字符串,但仅限该 url
在本批内唯一;重复 url 字符串会报错,必须传章节对象才能保证不写错章节。

回存的正文会自动套用书源的正文替换规则(`replaceRegex`)。没有回存的章节会自动
退回 `getContent` 单章下载,所以部分章节失败不影响同批其它章节,也不需要在脚本里自己重试。

手动缓存和阅读时的自动预下载都会使用批量。每批算一次书源并发率,批内脚本自己
发出的请求仍各自受并发率限制。

### 登录与发现
- 只设置 `loginUrl` 时使用 WebView 登录，不要求实现 `login`。
- 设置非空 `loginUi` 时必须实现顶层 `login` 函数。
- 设置非空 `exploreUrl` 时必须实现顶层 `explore` 函数。
- `loginUi` 和 `exploreUrl` 的空数组会被视为未配置，不要求对应函数。

`loginUi` 可直接写数组，也可写 JSON 字符串；数组中的每项必须具有非空 `name`。
登录函数内可通过 `source.getLoginInfo()` 读取用户填写的数据，并使用
`source.putLoginHeader(...)` 保存后续请求需要的登录头。旧版脚本可继续使用
`sourceApi.getLoginInfo()` 和 `sourceApi.putLoginHeader(...)`。

### 段评

段评由两个成对的顶层函数提供。只有同时声明 `getReviewSummary` 和 `getReviewDetail` 才会启用，缺少任意一个
函数时导入/保存会提示配对错误。可选声明 `getReviewReplies` 后，评论中的“查看更多回复”会按页调用它。
章节加载后先调用统计函数，点击正文段评图标时再调用详情函数。

```js
function getReviewSummary(chapter, book) {
    var json = JSON.parse(java.ajax(config.bookSourceUrl + "/review/summary?url=" + chapter.url));
    return json.map(function (item) {
        return {
            paraIndex: item.paraIndex,
            count: item.count,
            paraData: item.paraData
        };
    });
}

function getReviewDetail(chapter, book, paraIndex, paraData, page) {
    var json = JSON.parse(java.ajax(
        config.bookSourceUrl + "/review/detail?para=" + paraIndex + "&data=" + paraData + "&page=" + page
    ));
    return {
        items: json.items.map(function (item) {
            return {
                id: item.id,
                name: item.name,
                avatar: item.avatar,
                badge: item.badge,
                content: {
                    text: item.content,
                    replyCount: item.replyCount
                }
            };
        }),
        nextPageUrl: json.hasNext ? "more" : null
    };
}

function getReviewReplies(chapter, book, paraIndex, paraData, reviewId, page) {
    var json = JSON.parse(java.ajax(
        config.bookSourceUrl + "/review/replies?id=" + reviewId + "&page=" + page
    ));
    return {
        items: json.items || []
    };
}
```

- `getReviewSummary(chapter, book)` 返回数组，每项包含 `paraIndex`（正文段落序号，`-1` 表示章节标题）、`count`（评论数）和可选的
  `paraData`。`count` 小于等于 0 的条目不会显示图标；缺少 `paraData` 时默认使用段落序号字符串。
- `getReviewDetail(chapter, book, paraIndex, paraData, page)` 返回 `{items, nextPageUrl}`。每项的 `content` 必填，
  可返回文本或 `{text, replyToName, img, audio, time, likeCount, replyCount}`；`badge` 可返回字符串或字符串数组。其他可选字段包括
  `id`、`name`、`avatar` 和递归 `replies`；缺少可显示内容的条目会被忽略，递归回复会在界面中按顺序展示。
- `nextPageUrl` 只是是否继续请求的信号，不会作为 URL 使用。返回任意非空值表示还有下一页，返回 `null` 或省略表示结束；
  下一次调用会把 `page` 加一。
- `getReviewReplies(chapter, book, paraIndex, paraData, reviewId, page)` 是可选的回复分页函数，返回 `{items}`；
  `reviewId` 是主评论的非空 `id`，且详情项需要提供正数 `replyCount` 才会显示加载入口。页面从 `1` 开始，
  返回首批回复，空数组表示没有更多回复。声明该函数时详情项不要内嵌 `replies`；未声明时仍可使用内嵌回复。
  它必须与上述两个段评函数一起声明。
- `id` 和 `reviewId` 是不透明字符串。超过 JavaScript 安全整数范围的数字 ID 必须在 `JSON.parse` 前保留为字符串；
  一旦被 `JSON.parse` 舍入，应用无法恢复原值。
- 段评函数异常会记录到日志，详情加载错误同时显示在弹窗中；返回空数组表示没有内容。

### 运行环境与并发

函数运行时可使用 `java`、`source`、`sourceApi`、`baseUrl`、`cookie`、`cache` 和当前函数参数。
每次调用都会建立新的脚本作用域并重新执行主脚本，编译缓存不会保留顶层变量值。

#### Java String 包装边界

`key`、`baseUrl` 等直接绑定的字符串是 JS 原生字符串。从 Java 对象成员或 Java 方法取得的
字符串，例如 `book.bookUrl`、`chapter.title`、`chapter.url`、Jsoup 的 `.text()`/`.attr()`
以及 `java.ajax()` 返回值，则可能保留为 Java `String` 包装对象。两者显示和拼接结果相同，
但类型、真假值、严格相等和同名方法分派不同。

以下示例假设 `chapter.title` 为 `"第1章"`、`chapter.url` 为 `"https://a/b/"`、
`chapter.tag` 为 Java 空字符串：

|表达式|当前行为|
|---|---|
|`typeof chapter.title`|`"object"`|
|`typeof chapter.title.length`|`"function"`；Java 长度应调用 `chapter.title.length()`|
|`chapter.tag ? "T" : "F"`|`"T"`；包装后的 Java 空字符串仍是真值|
|`chapter.title === "第1章"`|`false`；使用宽松相等 `==` 才按文本相等|
|`chapter.url.replace(/b/, "X")`|可能因 Java `replace` 重载无法唯一选择而抛错|
|`chapter.url.split("/").length`|`4`；调用 Java `split(regex)`，会丢弃尾部空串|
|`chapter.url.split("/", -1).length`|`5`；Java 双参数重载可保留尾部空串|

需要使用 JS 的正则 `replace`、`split`、`.length` 属性、空串真假值或严格相等时，先用
`String(...)` 归一化：

```js
var url = String(chapter.url || "");
var title = String(chapter.title || "");
var tag = String(chapter.tag || "");

url.replace(/b/, "X");       // https://a/X/
url.split("/").length;       // 5，使用 JS split 语义
title.length;                 // 3，使用 JS length 属性
tag ? "T" : "F";             // F
title === "第1章";           // true
```

若明确需要 Java 语义，可以直接调用 `length()`、`indexOf(...)`、`split(regex, limit)` 等
Java 方法。不要依赖某个方法名恰好回落到 `String.prototype`；跨 Java/JS 边界后先归一化最稳妥。

- 不要依赖顶层可变变量在函数或请求之间传递状态。
- 不要假设搜索、详情、目录和正文一定按固定顺序执行。
- 同一个书源可能同时执行多个请求。
- 持久状态使用 `cache.put/get`、`source.put/get` 或
  `source.putVariable/getVariable`；旧版脚本中的 `sourceApi` 调用保持兼容。

脚本由 Rhino 执行。默认模式优先使用模板中的 `function` 和 `var` 写法，钩子应返回普通值。
需要 `async/await`、`import/export` 或定时器时，请显式开启下文的“现代 mainJs”模式。

### 导入、导出与分享

- 书源管理菜单的“新建 JS 书源”会打开内置模板。
- 本地 `.js`、`.txt` 文件、内容为脚本的在线地址和直接粘贴的脚本文本均可导入。
- 导入时以 `bookSourceUrl` 匹配已有书源，并使用 `lastUpdateTime` 判断是否为更新。
- 只选择一个 JavaScript 书源导出或分享时，生成以书源名称命名的 `.js` 原文。
- 多选或混合选择 JavaScript 与声明式书源时，仍导出 JSON 书源容器。
<!-- js-source-guide:end -->

## 书源扩展 API（Rhino）

以下用于 `mainJs` 和声明式 `@js:`，不是网页里的 WebView 接口。旧的 `ajax/post/getCookie/log(msg)` 仍可使用。默认同步模式的书源钩子返回普通值；启用下文的现代 `mainJs` 模式后，钩子可以返回 Promise。

### 查询当前引擎与扩展能力

`java.getCapabilities()` 返回本次可用能力的普通 JS 对象，适用于 `mainJs`、声明式 `@js:` 和书源请求头/动作脚本。每次取得独立对象，修改报告不会修改引擎或影响其他书源。

```js
var caps = java.getCapabilities();
if (!caps.apis.requestAll) throw Error('当前版本缺少批量请求能力');
var perBatch = caps.limits.maxBatchRequests; // 当前为 32
// 现代语法必须放在字符串中按能力选择，避免旧解析器在分支执行前就报语法错误。
var readName = caps.engine.syntax.optionalChaining
    ? Function('book', 'return book?.name;')
    : function(book) { return book == null ? undefined : book.name; };
```

|字段|含义|
|---|---|
|`apiVersion`|能力报告契约版本，当前为 `1`|
|`engine.name / languageMode`|`Rhino` / `ES6`；语言模式不表示支持全部 ES6 及之后的特性|
|`engine.syntax`|`letConst`、`arrowFunctions`、`templateLiterals`、`destructuring`、`defaultParameters`、`restParameters`、`spread`、`forOf`、`classes`、`optionalChaining`、`nullishCoalescing`、`asyncAwait` 的代表性探测结果|
|`engine.builtins`|`Promise`、`Map`、`Set`、`Uint8Array`、`ArrayBuffer`、`TextEncoder`、`TextDecoder` 是否有内建构造函数|
|`runtime`|默认 `evaluation:'synchronous'`；现代模式为 `'eventLoop'`，`modernMode`、`transpiledAsyncAwait`、`awaitableRequests`、`esModules`、`timers` 为 `true`；现代模式的 `topLevelAwait`、`importMetaUrl`、`fetch`、`abortController`、`byteStreams`、`asyncIteration`、`sourceMaps` 为 `true`|
|`apis`|`request`、`requestAsync`、`requestAll`、`crypto`、`store`、`font`、`sign`、`image`、`dom`、`log`、`perf` 是否提供；不代表 OCR 等能力在所有输入上都能成功|
|`limits`|`maxRequestBytes` / `maxResponseBytes` 均为 8 MiB，`maxBatchRequests:32`、`maxBatchConcurrency:8`、`maxBatchBytes` 为 16 MiB；实际并发还受 App 线程数设置影响|

语法探测在干净作用域中执行，并在进程内缓存结果；书源自行定义的同名变量或 polyfill 不会改变报告。结果针对代表性写法，不是完整的 ECMAScript 一致性认证。`asyncAwait` 只探测函数声明能否解析；内建 `Promise` 存在也不代表 App 会等待它。默认模式钩子应返回普通值，网络并发使用 `requestAll`。现代模式使用下文的转译器与本地模块加载器；`engine.syntax` 始终报告 Rhino 原生能力，不把转译能力冒充为原生支持。

新增的 `font/sign/image/dom/crypto/store` 命名空间使用显式属性访问（例如 `java.crypto`），不参与 `with(java)` 的裸名称解析，以免捕获旧书源的同名局部变量。Java 对象的 `in` 属性存在性检查也不包含这些命名空间；检测扩展接口请使用 `java.getCapabilities().apis` 或 `typeof java.crypto`。

### 参数校验与错误处理

扩展 API 内部的参数校验失败以 JS `TypeError` 抛出，例如无效 URL、非法超时、批量并发数超限或未知日志级别。可以统一检查 `e.name`、`e.message`；不要依赖错误消息全文。Java 方法分派阶段的参数数量/类型错误仍由 Rhino 处理。任务取消继续向外传播，不能作为网络失败或普通参数错误吞掉。

```js
try {
    java.request('GET', '/relative-url');
} catch (e) {
    if (e instanceof TypeError) java.log('warn', e.message);
    else throw e;
}
```

### 请求与二进制

```js
// url 为书源提供的绝对 http(s) URL；null 表示不传头/正文/选项。
// 简写：java.request('GET', url)、java.request('GET', url, headers)、
//       java.request('POST', url, headers, body)。选项仍放第五个参数。
function fetchChapter(url) {
    var r = java.request('GET', url, {Accept: 'text/plain'}, null,
        {responseType:'text', timeoutMs:10000, retries:1, followRedirects:true, proxy:false});
    if (r.status !== 200) throw Error('HTTP ' + r.status);
    var types = r.headers['content-type'] || []; // 小写键，每个值都是数组；重复头不折叠
    return r.body; // 文本按 Content-Type 的 charset 解码，缺省 UTF-8
}
function postBytes(url) {
    return java.request('POST', url, {'Content-Type':'application/octet-stream'},
        new Uint8Array([0,255,128,65]), {responseType:'bytes'}).bytes; // Uint8Array，不解码文本
}
```

- `proxy` 省略或 `true`：继承书源/系统代理；`false`：直连；字符串：使用指定代理。新接口使用 OkHttp 和系统 TLS 校验，以便逐跳执行重定向策略，不经 Cronet。
- `responseType` 省略或为 `'both'` 时仍返回 `{status,headers,body,bytes}`，旧书源无需修改。`'text'` 只解码 `body` 字符串，不创建 `bytes`；`'bytes'` 只返回 `bytes`（`Uint8Array`），不解码也不返回 `body`。三种模式都有 `status` 和 `headers`；空响应的正文是空字符串或零长度字节数组，不是 `null`。
- `timeoutMs` 单位为毫秒，请求准备完毕后开始计时，覆盖排队、重试、重定向和读取正文；`retries` 为额外尝试次数 0–3，默认 0。仅传输错误或 HTTP 502/503/504 重试；服务器要求稍后再试（`Retry-After` 非零）时直接返回，不提前重发。POST 等非幂等方法还须显式 `retryNonIdempotent:true`。4xx/5xx 正常返回 `status`，传输失败可 `try/catch`。
- 默认跟随最多 10 次重定向；`followRedirects:false` 返回原始 3xx。换源（协议、主机或端口变化）不转发自定义请求头；源登录头仅用于同源请求。`bytes` 是响应实体，不是流；默认由 OkHttp 透明解压，自行设置 `Accept-Encoding` 时须处理相应编码。请求与响应均限 8 MiB。
- 请求头规则内也可以调用 `java.request`。内层请求不会再次执行同一书源的请求头规则；它需要的自定义头请显式传入。

### 批量请求：并行读取分页目录

`java.requestAll(requests[, opts])` 在网络层并发，Rhino 调用仍是同步的，不需要 `Promise` 或 `await`。返回数组与输入**一一对应、顺序相同**，不是按先下载完的页面排序。

```js
// pageUrls 已按目录页码排列，每页约定返回 {chapters:[...]}。
function fetchTocPages(pageUrls) {
    var chapters = [];
    for (var offset = 0; offset < pageUrls.length; offset += 32) {
        var pages = java.requestAll(pageUrls.slice(offset, offset + 32), {
            responseType:'text', concurrency:3, timeoutMs:10000
        });
        pages.forEach(function(page, i) {
            if (page.error || page.status !== 200) {
                // 不悄悄返回缺页目录；也可在这里记录失败页，稍后单独重试。
                throw Error('目录第 ' + (offset+i+1) + ' 页：' + (page.error ? page.error.code : 'HTTP ' + page.status));
            }
            chapters = chapters.concat(JSON.parse(page.body).chapters);
        });
    }
    return chapters;
}
```

- `requests` 必须是 JS 数组，最多 32 项；空数组返回 `[]`。每项可以是绝对 HTTP(S) URL（GET），或 `{url, method?, headers?, body?, opts?}`。批次 `opts` 中的 `responseType`、`timeoutMs`、`retries`、`retryNonIdempotent`、`proxy` 和 `followRedirects` 是各项的默认值；条目内的 `opts` 可逐项覆盖。
- `concurrency` 为 1–8 的整数，默认 4；实际并发还受 App 线程数设置和书源并发率限制。整批请求头和上传正文准备好之后，才开始各项的超时计时；等待本批空位或书源限速也计时。
- 收到 HTTP 响应的条目返回与 `request` 相同的字段，另有 `error:null`，包括 404/503。单项失败返回 `{status:0,headers:{},error:{code,message}}`，没有 `body`/`bytes`，其余项继续。`code` 可能为 `invalid_request`（条目参数错误）、`timeout`、`network_error`、`response_too_large`（单项超限）或 `request_error`（例如重定向过多）。
- 单个请求体、单个响应体各限 8 MiB；整批待上传的请求体合计最多 16 MiB。`maxTotalBytes` 限制整批读取的响应实体字节数（1 至 16777216，默认 16 MiB，包含重试及中途失败已读的字节），不是 JS/JVM 内存占用上限。批次参数非法、上传总量超限或响应总量超限会**整批抛错**，不会返回部分数组。响应总量超限会取消在途请求；书源任务被取消时也会关闭在途请求并停止排队项，不返回逐项错误。

### 摘要、加密、protobuf

```js
var c = java.crypto;
var md5 = c.md5('abc'), sha1 = c.sha1('abc'), sha256 = c.sha256('abc'); // 小写 hex
var mac = c.hmac('sha256','key','message'); // 算法、密钥、消息
var b64 = c.base64Encode(new Uint8Array([0,255])); // AP8=
var bytes = c.base64Decode(b64);                   // Uint8Array；可选第二参 'text'
var cipher = c.aesEncrypt('章节');                  // CBC，按源默认密钥，输出 Base64
var text = c.aesDecrypt(cipher, {output:'text'});   // 还原 UTF-8 字符串
var opts = {mode:'ECB',key:'0123456789abcdef',output:'bytes'};
var encryptedBytes = c.aesEncrypt('章节',opts);
var originalBytes = c.aesDecrypt(encryptedBytes,opts);
function roundTripRsa(publicPem, privatePem, value) {
    var encrypted = c.rsaEncrypt(value, publicPem); // X.509 PUBLIC KEY
    return c.rsaDecrypt(encrypted, privatePem, {output:'text'}); // PKCS#8 PRIVATE KEY
}
var schema = {id:{id:1,type:'varint'},points:{id:2,type:'fixed32',repeated:true},
              title:{id:3,type:'string'},stamp:{id:4,type:'fixed64'},payload:{id:5,type:'bytes'}};
var wire = c.protobuf.encode(schema,{id:'18446744073709551615',points:[1,2],title:'阅读',stamp:'0',payload:[0,255]});
var message = c.protobuf.decode(schema,wire); // message.id 保留全部 64 位
```

密钥和 IV 的字符串均按 UTF-8，不是十六进制；二进制可用 `Uint8Array`/`ArrayBuffer`/字节数组。AES 支持 CBC/ECB、`padding:'pkcs7'`（默认）或 `'none'`；传显式 CBC `iv` 时密文不带前缀，否则随机 16 字节 IV 附在密文开头。默认密钥由本机 Android Keystore 保护，不随备份迁移；跨设备互通请传显式 key。ECB 仅用于兼容原协议。RSA 默认 OAEP SHA-256（MGF1 也是 SHA-256），旧协议可传 `{padding:'pkcs1'}`，仅用于单块短消息。加密默认 Base64、解密默认字节；`output` 也可指定 `'bytes'` 或 `'base64'`。

protobuf 只处理表中列出的字段，不需要 `.proto` 或动态加载代码。`varint`、`fixed64` 为无符号整数，解码始终返回十进制字符串；大于 JS 安全整数的值必须以字符串传入。重复数值支持读 packed/unpacked，写 unpacked；未知字段跳过。

### 分源存储、日志和计时

```js
java.store.set('prefs',{font:'large'},3600); // TTL 秒；省略或 0 表示不过期
var prefs = java.store.get('prefs');         // JSON 值；不存在或已过期返回 null
var removed = java.store.remove('prefs');    // 是否删除了现存值
var timer = java.perf('解析目录');
java.log('info','开始解析');                  // debug/info/warn/error（大小写均可）
var elapsedMs = timer.end();                 // 毫秒；重复 end() 不二次记日志
```

存储以 `bookSourceUrl` 隔离，每源 1 MiB（UTF-8 持久化数据含键和元数据），键最多 1024 UTF-8 字节。超配额抛错，先前内容不变；不是全局 `cache`，不接受函数。计时器按实例独立，同名可嵌套。

### 字体、签名、图片和 DOM 插件

规则内直接注册并使用。纯 JS 源还可以用 `config.sourceApiVersion: 1` 显式启用 `setup(api)`：导入检查时不调用，运行时在每次业务钩子前调用。同名旧函数不会被自动执行。注册是本次规则调用私有的，函数不能写入 `store` 或跨线程复用；可复用代码放已有 `jsLib` 中。

```js
// mainJs 配置示意；保留书源自己的 search/getChapters/getContent 等函数。
var config = {bookSourceUrl:'https://fixture.invalid',bookSourceName:'本地示例',sourceApiVersion:1};
function setup(api) {
    api.font.register('spaces',function(text){ return text.replace(/\u3000/g,' '); });
    api.sign.register('demo',function(headers,params){
        headers['X-Content-Digest'] = api.crypto.sha256(params.text);
        return {headers:headers,params:params};
    });
}
function example() {
    java.store.set('font:basic',{'\uE001':'阅','🟦':'读'});
    var a = java.font.decode('\uE001🟦！','basic'); // 阅读！；未映射的码点原样保留
    var b = java.font.decode('a　b','spaces');    // 自定义 decoder 优先于同名表
    var signed = java.sign.apply('demo',{}, {text:a}); // 原始 headers/params 不会被修改
    var doc = java.dom.parse('<section><a href="/c">正文</a></section>','https://fixture.invalid/');
    var link = doc.first('section > a'); // 无匹配返回 null
    return [link.attr('abs:href'), link.text(), link.parent().tag(), doc.select('a').length,
            doc.xpath('//a')[0].html(), link.parent().children().length, b, signed.headers];
}
function readImage(url) {
    var r = java.request('GET',url,null,null,{responseType:'bytes'}); // 图片只取字节
    if (r.status !== 200) throw Error('HTTP '+r.status);
    return {sha256: java.image.hash(r.bytes), text: java.image.ocr(r.bytes)};
}
```

`dom.parse` 仅解析传入的 HTML，不加载子资源。CSS/XPath 返回元素数组（最多 2048 项）；XPath 请用元素表达式，如 `//a`，再以 `text()/attr()` 取值。图片哈希是原始文件字节的 SHA-256，不是感知哈希。OCR 仅识别传入的编码图片，不读取屏幕、路径或 URL；上限 8 MiB / 400 万像素，使用本机中文 ML Kit。30 秒超时，离开书源任务会取消等待；底层已提交的识别任务结束后才释放位图。


### 现代 mainJs：async/await、模块与定时器

在 `mainJs` 的第一条注释中显式启用（允许前导空白和 BOM）：

```js
// @legado-js: modern
export const config = {
    bookSourceUrl: 'https://example.com',
    bookSourceName: '现代 JS 示例',
    sourceApiVersion: 1,
    modules: {
        './lib/title.js': "export function clean(text) { return text.trim(); }"
    }
};

import { clean } from './lib/title.js';

export async function search(key, page) {
    const response = await java.requestAsync(
        'GET', config.bookSourceUrl + '/search?q=' + encodeURIComponent(key) + '&page=' + page
    );
    // 按站点协议解析 response.body，转换为阅读原有的搜索结果字段。
    const items = JSON.parse(response.body);
    return items.map(item => ({
        name: clean(item.name),
        bookUrl: item.url,
        author: item.author || ''
    }));
}

export async function getChapters(book) {
    const response = await java.requestAsync('GET', book.bookUrl + '/chapters');
    return JSON.parse(response.body); // 每项仍须符合原有目录字段约定
}

export async function getContent(chapter, book, nextChapterUrl) {
    const response = await java.requestAsync('GET', chapter.url);
    return response.body;
}
```

实际执行器仍是 Rhino。App 内置固定版本 Babel 7.28.5，在私有编译作用域中把现代语法和模块转为兼容代码；编译结果按源码与文件名缓存。首次使用要初始化转译器，耗时和内存高于同步书源；运行时不下载编译器。普通旧书源、声明式 `@js:`、`jsLib`、登录和请求头脚本不会自动转译。`eval`/`Function` 中动态生成的现代代码也不会自动转译。

现代模式的 `search/getBookInfo/getChapters/getContent` 等 `mainJs` 钩子，以及显式启用的 `setup` 可以返回普通值或 Promise，App 等待完成后沿用原来的结果格式。顶层现在可以使用 `await` 完成初始化，也可继续在 `setup` 中返回 Promise。顶层异步操作必须被 `await` 或由入口返回的 Promise 链等待；游离任务不会自动延长调用。返回结果后，尚未完成的请求、响应流和全部定时器会取消清理。

导入现代书源时只读取静态配置与函数声明，不执行顶层代码、模块或 `setup`。`config` 必须是可静态读取的字面量对象（字符串、数字、布尔、null、数组、对象，无表达式求值）；业务代码仍可使用完整转译语法。入口钩子使用具名函数声明、函数表达式变量或箭头函数变量；可加 `export`，不支持默认导出整个钩子对象。

#### await 网络请求与并发

`java.requestAsync(method, url, headers?, body?, opts?)` 参数、响应格式与 `java.request` 一致，返回 Promise。传参错误同步抛 `TypeError`；传输错误拒绝 Promise，可用 `try/catch` 捕获。HTTP 4xx/5xx 仍返回响应，由书源检查 `status`。

```js
async function loadPair(urlA, urlB) {
    try {
        const [a, b] = await Promise.all([
            java.requestAsync('GET', urlA, null, null, {timeoutMs: 10000}),
            java.requestAsync('GET', urlB, null, null, {responseType: 'bytes'})
        ]);
        return {text: a.body, bytes: b.bytes};
    } catch (error) {
        java.log('warn', error.message);
        throw error;
    }
}
```

两个请求在后台并行执行，所有 JS 回调、响应对象和 `Uint8Array` 创建都在本次调用的 JS 线程中完成。每次调用最多提交 32 个异步请求，最多同时运行 8 个（还受 App 线程数设置影响）；全部异步上传、下载各有 16 MiB 总预算，单请求沿用 8 MiB 限制。App 任务取消会传播给网络请求与事件循环。

#### 本地 ES 模块

支持静态 `import`、具名/默认 `export`、转导出和动态 `import()`。模块转成 CommonJS，在本次调用内缓存，循环依赖使用 CommonJS 的部分导出语义；不承诺完整原生 ESM 的循环绑定与初始化语义。不同调用各有自己的模块状态。

模块优先从 `config.modules` 中读取，否则从当前书源隔离的 `java.store` 读取字符串。持久模块的键为 `module:` 加规范化绝对路径，例如：

```js
// 可在一次 setup 中保存，后续调用可用 import 引入。
java.store.set('module:/lib/sign.js', "export function sign(s){return s + ':v1'}");
// 对应：import { sign } from './lib/sign.js';
// 或：const { sign } = await import('./lib/sign.js');
```

主文件为 `/main.js`，相对路径按导入文件解析，模块名须以 `.js` 结尾。每次调用最多 32 个依赖模块、总源码上限 1 Mi 字符，单文件上限 512 Ki 字符；持久模块还受 `java.store` 原有配额和 TTL 约束。不会自动访问 URL、设备文件、Node 内建模块或 npm。需要 npm 库时，应先将适用的纯 JS 库整理成本地模块。支持顶层 `await`（含 `for await`）与 `import.meta.url`，后者是 `legado:/main.js` 或 `legado:/lib/name.js` 这样的本地标识。静态依赖在导入方继续执行前完成初始化；含异步初始化的循环依赖会报告 `Async module cycle` 和路径，不会一直等待。同步循环仍使用 CommonJS 部分导出语义。

#### 受控定时器

提供 `setTimeout(fn, delay, ...args)`、`setInterval(fn, delay, ...args)`、`clearTimeout(id)`、`clearInterval(id)` 和 `queueMicrotask(fn)`。定时器只接收函数，延迟范围 0～30000 毫秒；零间隔 interval 按最少 1 毫秒处理。

```js
async function waitThenRead(url) {
    await new Promise(resolve => setTimeout(resolve, 100));
    return (await java.requestAsync('GET', url)).body;
}
```

每次调用最多 64 个活动定时器、1024 次定时回调，整个现代运行阶段最多 30 秒（含请求等待；不含主文件首次转译）。定时器在等待入口或 `setup` 返回的 Promise 时运行，属于本次调用；不会在阅读页面后台常驻。没有活动请求、定时器却始终未完成的 Promise 会立即报错，避免无限等待。耗时 JS 循环同样受取消与时间预算约束。


#### fetch、取消与超时

现代模式提供 `fetch`、`Headers`、`Request`、`Response`。收到响应头即返回 Response，正文按需读取；HTTP 4xx/5xx 不会自动抛错。`response.headers.get(name)` 不区分大小写。支持 `text()`、`json()`、`arrayBuffer()`、`bytes()`，正文只能消费一次。请求正文接受字符串、URLSearchParams、文本型 FormData、ArrayBuffer 或 typed array。FormData 目前仅支持文本字段；fetch 会自动生成 multipart boundary 并设置匹配的 Content-Type。

```js
async function loadJson(url) {
    return withTimeout(async signal => {
        const response = await fetch(url, {
            signal,
            headers: {'Accept': 'application/json'},
            redirect: 'follow', // follow / manual / error
            legado: {timeoutMs: 10000, retries: 1, proxy: false}
        });
        if (!response.ok) throw Error('HTTP ' + response.status);
        return await response.json();
    }, 12000);
}
```

`legado` 接受 `java.request` 的网络选项，响应固定以字节流读取。`proxy:false` 禁用代理。`AbortController.abort(reason)` 能取消底层连接；`signal.throwIfAborted()`、`AbortSignal.abort(reason)`、`AbortSignal.timeout(ms)`、`AbortSignal.any(signals)` 可组合使用。`withTimeout(factory, ms, {signal}?)` 给 factory 传入取消信号；必须将此信号传给 fetch 或 sleep，才能取消其中的工作。时长范围 0～30000 毫秒；`sleep(ms, {signal}?)` 同样可取消。

`mapConcurrent(values, limit, asyncFn)` 保持结果顺序，限制活动任务数量（1～8），最多 1024 项；出现错误后停止分配新任务，已运行的任务仍由其取消信号或调用结束负责回收。

流式响应会占用网络并发槽，直到正文读完或取消。批量抓取时，应在 `mapConcurrent` 的回调内读完正文，例如 `await mapConcurrent(urls, 4, async url => (await fetch(url)).text())`。同时打开超过并发上限的响应、等待全部响应头后才读取正文，会让后续请求一直等待空位；不再需要的响应请调用 `response.body.cancel()`。

#### 字节流、异步迭代和 SSE

`response.body.getReader().read()` 返回 `{done, value}`，value 是 Uint8Array；可 `await reader.cancel()` 关闭连接，然后 `reader.releaseLock()`。也可直接异步迭代，`break`、`return` 和异常退出会取消流。

```js
async function readTextStream(url) {
    const response = await fetch(url);
    const decoder = new TextDecoder('utf-8', {fatal: true});
    let text = '';
    for await (const bytes of response.body) {
        text += decoder.decode(bytes, {stream: true});
    }
    return text + decoder.decode();
}

async function firstEvent(url) {
    const response = await fetch(url, {headers: {Accept: 'text/event-stream'}});
    for await (const event of readSSE(response)) {
        // event: {event, data, id, retry?}；多行 data 用换行连接。
        return event.data;
    }
    return '';
}
```

`readSSE(response)` 处理分块 UTF-8、CR/LF/CRLF、多行 data、注释、event/id/retry 字段；单事件上限 1 Mi 字符。它不自动重连，不会在规则返回后继续监听；仍受整次调用 30 秒与下载预算限制。

也可 `new ReadableStream({start(controller), pull(controller), cancel(reason)})` 构建字节流。仅接受 Uint8Array 块，按读者需求触发 pull，排队数据最多 8 MiB；同一 reader 不允许同时发起多个 read。

#### URL 与文本编码

```js
const url = new URL('/search', 'https://example.org');
url.searchParams.set('q', '阅读');
url.searchParams.append('tag', '小说');
const encoded = new TextEncoder().encode('阅读😀');
const decoded = new TextDecoder('utf-8').decode(encoded);
```

URL 的 search 与 searchParams 双向同步；URLSearchParams 支持重复键、append/set/get/getAll/has/delete/sort、迭代。FormData 支持文本字段的 append/set/get/getAll/has/delete、forEach 与迭代，保留重复字段和插入顺序；字段名不能包含 CR、LF 或 NUL，双引号与反斜杠会转义。TextEncoder 提供 UTF-8 encode/encodeInto；TextDecoder 支持流式 decode、fatal、ignoreBOM，编码支持 UTF-8、UTF-16LE/BE、Windows-1252（含 latin1/ascii 别名）、GB18030（含 gbk/gb2312 别名）、Big5。

这些接口是适合书源的有限 Web API：URL 只支持 HTTP(S)，解析基于 OkHttp，部分规范化细节与浏览器不同；没有 Blob、文件型 FormData、完整浏览器 Request、BYOB、tee、pipeTo/pipeThrough。使用 FormData 时不要手动填写与实际正文 boundary 不一致的 Content-Type。实时响应流不支持 clone()，内存 Response 可以 clone()。不提供浏览器 DOM 全局环境或 Node 环境。

#### 模块版本、别名与库包

配置可声明精确版本与依赖，不支持 semver 范围或自动下载。模块仍按书源隔离。

```js
export const config = {
    // 其它书源配置……
    moduleBundle: true,
    moduleManifest: {
        aliases: {signer: '/lib/sign.js'},
        versions: {'/lib/sign.js': '1.0.0'},
        dependencies: {'/main.js': {'/lib/sign.js': '1.0.0'}}
    }
};
// import {sign} from 'signer';
```

`config.modules` 优先，其次是 `java.store` 的单模块键，最后是当前书源的库包。配置的 manifest 会覆盖库包同名声明；`moduleBundle:true` 开启库包 manifest 加载。库包源码可随时作为缺失模块的后备。

```js
const bundle = {
    formatVersion: 1,
    modules: {'/lib/sign.js': 'export function sign(s){return s+":v1"}'},
    manifest: {
        aliases: {signer: '/lib/sign.js'},
        versions: {'/lib/sign.js': '1.0.0'},
        dependencies: {'/main.js': {'/lib/sign.js': '1.0.0'}}
    }
};
java.modules.validate(bundle);      // {valid:true,moduleCount:1}，不执行模块
java.modules.importBundle(bundle);  // 完整校验后整体替换，失败保留旧包
const copy = java.modules.exportBundle(); // 无库包时返回 null
java.modules.removeBundle();
```

库包持久化沿用 java.store 容量限制；JSON 开销计入配额。导入时校验路径、模块数、源码量、可编译性、静态 import 存在性和精确依赖版本。不会执行被导入的模块，也不会自动安装其依赖；下一次调用重新加载已更新的包。

#### 错误定位与编译资源

现代转译保留 Source Map。入口与模块异常尽量映射到原始模块路径、行列；未映射位置标记 generated。未处理 Promise 拒绝记录为 ERROR 日志，已 catch 的错误不重复报告。动态 eval/Function 的代码没有原文件映射。

```js
java.log('debug', JSON.stringify(java.modules.compilerStats()));
// cacheHits/cacheMisses/cachedChars/compileMs/initializationMs/compilerLoaded
java.modules.clearCompilerCache();      // 只清编译结果
java.modules.clearCompilerCache(true);  // 同时释放私有 Babel 编译作用域
```

编译缓存为进程内 2 Mi 字符 LRU（含源码、映射和转译结果），不持久化到磁盘。统计为进程累计值。系统报告内存紧张时，App 在后台清缓存并释放编译器，下一次现代调用重新初始化；运行中的书源作用域不受影响。首次初始化时间需要结合具体手机测量，不能用缓存命中次数代表真机性能。单次调用最多 4096 个异步操作及 65536 个被跟踪的 Promise，避免无限流和微任务耗尽资源。
