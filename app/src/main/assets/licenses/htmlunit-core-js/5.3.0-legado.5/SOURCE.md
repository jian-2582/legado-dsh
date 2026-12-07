# htmlunit-core-js 5.3.0-legado.5

This is a minimal local patch on `5.3.0-legado.4`; the base JAR is retained in the adjacent version directory.
The base source revisions and license records remain as documented in legado.4:

- Packaging: `mgz0227/htmlunit-core-js@3eb5071cdca4a357119d1063a53d5f2d47984ed2`
- Rhino: `mgz0227/htmlunit-rhino-fork@76460c0312bfd351df6f2bb11168102cdb54170a`
- Original scope sources: `rhino/src/main/java/org/mozilla/javascript/{WithScope,ScriptRuntime}.java` at that Rhino revision.

`WithScope.get(String, VarScope)` and both optimized `ScriptRuntime.nameOrFunction` lookup paths now honor `has` exclusions for `NativeJavaObject` hosts before reading a bare name. This prevents new explicit host namespaces from capturing legacy locals inside `with(java)` and nested eval. JS objects and E4X objects retain their existing lookup behavior. No other engine source is changed.

The checked-in `src/org/htmlunit/corejs/javascript/{WithScope,ScriptRuntime}.java` files contain the complete modified sources (with package relocation matching the base JAR); `with-scope-java-host.patch` records the code changes after relocation.

Rebuild from this project root with Python 3 and JDK 21 (the output targets Java 17):

```powershell
python third_party/maven/org/htmlunit/htmlunit-core-js/5.3.0-legado.5/rebuild.py
```

Set `JAVA_HOME` first, or pass `--javac /path/to/javac`. The script verifies the base SHA-256, compiles the two sources (including ScriptRuntime nested classes), and preserves every other JAR entry except the manifest implementation version. It uses only Python's standard library and the JDK. The resulting JAR contains no external new dependencies.

SHA-256 of `htmlunit-core-js-5.3.0-legado.5.jar` (JDK 21.0.5):

```text
9267c93fe1dd715e6f094e64581ab6756195734fd4092655b424701c318252a0
```

MPL 2.0 source changes and the inherited licenses/notices are distributed in `app/src/main/assets/licenses/htmlunit-core-js/5.3.0-legado.5/`, including the complete modified sources, patch and rebuild script. The adjacent legado.4 source records identify the original unmodified build.
