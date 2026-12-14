# Release 混淆规则：保留 JNI、WebView JS Bridge、枚举与反射绑定入口

# OpenRender JNI 符号按包名/类名/方法名固定绑定
-keep class com.hxy.codeforge.render.OpenRenderNative { *; }

# WebView @JavascriptInterface 桥接（交互卡片、HTML 预览、内置浏览器元素拾取）
-keepattributes *Annotation*
-keepclassmembers class * {
    @android.webkit.JavascriptInterface <methods>;
}
-keep class com.hxy.codeforge.ui.browser.PageBridge$AndroidBridge { *; }

# 枚举 valueOf/values 供持久化配置反序列化
-keepclassmembers enum * {
    public static **[] values();
    public static ** valueOf(java.lang.String);
}

# OkHttp / OkIO 反射与可选依赖探测
-dontwarn okhttp3.**
-dontwarn okio.**
-dontwarn javax.annotation.**
-keepattributes Signature, InnerClasses, EnclosingMethod
-keep,allowobfuscation,allowshrinking class okhttp3.WebSocketListener

-dontwarn org.json.**
-dontwarn kotlinx.coroutines.debug.**
-dontwarn com.google.errorprone.annotations.**

# 保留行号与源文件信息配合 mapping.txt 定位堆栈
-keepattributes SourceFile, LineNumberTable
-renamesourcefileattribute SourceFile
