# Flutter / DSH 原生侧通过 MethodChannel 与 Dart 交互，类名靠字符串注册，
# 不能被 R8 改名或移除。
-keep class io.flutter.** { *; }
-keep class io.flutter.plugins.** { *; }
-keep class io.github.ccch1mneyyy.dsh_app.** { *; }
-keep class rikka.shizuku.** { *; }
-keep class com.google.mlkit.** { *; }
-keep class org.conscrypt.** { *; }

# GeneratedPluginRegistrant 由 Flutter embedding 反射加载
-keep class io.flutter.plugins.GeneratedPluginRegistrant { *; }

# PRoot 通过 JNI 加载的 native 方法
-keepclasseswithmembernames class * {
    native <methods>;
}
