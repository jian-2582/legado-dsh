# Rhino 离线书源回归样例

这些是根据现有书源常见写法构造的最小样例，不是生产站点抓取记录。没有登录信息或外部网络依赖。

- `main.js`：真实 `JsSourceEngine` 的 search → getBookInfo → getChapters → getContent 钩子；通过 setup 注册字体解码器。
- `helpers.js`：现有 jsLib 机制复用的公共解析函数，显式传入每次调用的 java 对象。
- `pages.json`：固定搜索、详情、目录和两章正文 HTML；包含相对链接、中文和字体映射字符。
- `SourceRuleCorpusTest`：同一组页面走 mainJs 和声明式 @js 两条路径，检查结果。
- `SourceRhinoSyntaxTest`：当前引擎的代表性 ES6、旧书源块级变量兼容、E4X、间接 eval 和 Function 作用域回归。
- `SourceCapabilitiesTest`：能力报告跨入口一致性、对象隔离、参数错误和取消传播。

新增样例时保留最小可复现输入和确定的预期值。需要外站登录或实时状态的回归用例，先录制并脱敏，再加入本目录；不要让单元测试依赖外站可用性。

运行（Windows 项目根目录）：

```powershell
.\gradlew.bat :app:testAppDebugUnitTest --tests 'io.legado.app.help.sourceapi.*' --tests 'io.legado.app.JsEngineCapabilitiesTest' --tests 'io.legado.app.SourceCompatibilityTest' --tests 'io.legado.app.Rhino*' --tests 'io.legado.app.model.jsSource.JsSourceEngineTest' --tests 'io.legado.app.model.CryptoJsCompatibilityTest'
```
