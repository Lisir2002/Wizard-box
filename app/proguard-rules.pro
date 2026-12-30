# 内核绑定类：gomobile 生成的 Java 类通过类名绑定 JNI 符号，不能被混淆或移除
-keep class mobilecore.** { *; }
-keep class go.** { *; }
-dontwarn mobilecore.**
-dontwarn go.**

# 工作目录切换：按类名与方法名绑定 JNI 符号
-keep class com.wizard.wmb.vpn.NativeWorkDir { *; }

# OkHttp 与其可选依赖
-dontwarn okhttp3.**
-dontwarn okio.**
-dontwarn org.conscrypt.**
-dontwarn org.bouncycastle.**
-dontwarn org.openjsse.**

# 公式渲染：jlatexmath 通过类名反射加载字体、符号与解析类，不能被混淆或移除
-keep class org.scilab.forge.jlatexmath.** { *; }
-keep class ru.noties.jlatexmath.** { *; }
-dontwarn org.scilab.forge.jlatexmath.**
-dontwarn ru.noties.jlatexmath.**

# 协程：保留调度器工厂与异常处理器的类名，供运行时按名查找
-keepnames class kotlinx.coroutines.internal.MainDispatcherFactory {}
-keepnames class kotlinx.coroutines.CoroutineExceptionHandler {}

# 调试日志剥离：release 混淆时移除 android.util.Log.d / Log.v 调用，只留 WARN 及以上
-assumenosideeffects class android.util.Log {
    public static int d(...);
    public static int v(...);
}

# Code Mode 脚本引擎：Rhino 的 Java 互操作辅助类引用了 Android 不提供的 java.beans，
# 沙箱本身已禁用 Java 访问，这里忽略缺失类并保留引擎实现，避免 R8 裁剪掉反射用到的类
-keep class org.mozilla.javascript.** { *; }
-dontwarn java.beans.**
-dontwarn org.mozilla.javascript.**

# PDF 提取：PDFBox 通过反射加载安全处理器、字体与字形类，保留实现与资源绑定
-keep class com.tom_roush.pdfbox.** { *; }
-keep class com.tom_roush.fontbox.** { *; }
-keep,allowobfuscation class * extends com.tom_roush.pdfbox.pdmodel.encryption.SecurityHandler {
    public <init>(...);
}
-dontwarn com.tom_roush.**

# CMFA 内核桥接层：libbridge.so 按固定包名/类名/方法名回调 Kotlin，JNI 反射解析，禁止混淆与裁剪
-keep class com.github.kr328.clash.core.bridge.** { *; }
-keep class kotlinx.coroutines.CompletableDeferred { *; }
-keep class kotlin.Unit { *; }
-dontwarn com.github.kr328.clash.core.bridge.**


# 微信兼容无障碍读取：FQCN 必须保持系统同名 SelectToSpeakService，防止 R8 混淆改名导致微信无法识别
-keep class com.google.android.accessibility.selecttospeak.SelectToSpeakService { *; }

# 内置 Apple 实验环境（iDroid）：JNI、ContentProvider、Shizuku 与大量反射按类名/方法名绑定，整模块保留
-keep class com.wizard.wmb.idroid.** { *; }
-dontwarn com.wizard.wmb.idroid.**
# libidroidpanel.so 的 JNI 导出符号固定为 Java_dev_idroid_panel_*，必须保留原始包名/类名/方法名。
-keep class dev.idroid.panel.** { *; }
-dontwarn dev.idroid.panel.**
-keep class moe.shizuku.** { *; }
-keep class rikka.shizuku.** { *; }
-keep class rikka.sui.** { *; }
-dontwarn moe.shizuku.**
-dontwarn rikka.shizuku.**
-dontwarn rikka.sui.**
-keep class org.lsposed.hiddenapibypass.** { *; }
-dontwarn org.lsposed.hiddenapibypass.**
