# Add project specific ProGuard rules here.
# You can control the set of applied configuration files using the
# proguardFiles setting in build.gradle.
#
# For more details, see
#   http://developer.android.com/guide/developing/tools/proguard.html

# If your project uses WebView with JS, uncomment the following
# and specify the fully qualified class name to the JavaScript interface
# class:
#-keepclassmembers class fqcn.of.javascript.interface.for.webview {
#   public *;
#}

# Uncomment this to preserve the line number information for
# debugging stack traces.
#-keepattributes SourceFile,LineNumberTable

# If you keep the line number information, uncomment this to
# hide the original source file name.
#-renamesourcefileattribute SourceFile
-dontwarn **
# A 分支（1.4.7r56 起）发布版一直关闭混淆：本工程大量使用反射/类名反序列化，
# 保持与 A 的历史发布行为一致，避免 release 包因混淆在运行期崩溃。
-dontobfuscate
-keepattributes LineNumberTable,SourceFile,EnclosingMethod,Signature,Exceptions,InnerClasses

# === Reflection: ContextBridge ===
# ContextImpl, ActivityThread, LoadedApk are framework classes (can't be obfuscated)
# But the reflection methods themselves are called by name string
-keep class top.xjunz.tasker.bridge.ContextBridge { *; }

# === Reflection: Shizuku 服务启动入口（Android 7.x 上"发生错误"的根因）===
# ShizukuAutomatorServiceController 用 ShizukuAutomatorService::class.java.name 这个
# 字符串在独立进程里 Class.forName(...).newInstance()，R8 追不到这条反射边，
# 会把整条依赖链当死代码收缩掉。实测收缩后果：top.xjunz.tasker.uiautomator 包
# （coroutine-ui-automator 模块）0 个类进 dex → ContextUiAutomatorBridge 因父类
# CoroutineUiAutomatorBridge 缺失而验证失败 → 服务进程启动崩溃、界面弹"发生错误"。
-keep class top.xjunz.tasker.service.ShizukuAutomatorService { *; }
-keep class top.xjunz.tasker.service.A11yAutomatorService { *; }
-keep class top.xjunz.tasker.uiautomator.** { *; }
-keep class top.xjunz.tasker.bridge.ContextUiAutomatorBridge { *; }
-keep class top.xjunz.tasker.bridge.A11yUiAutomatorBridge { *; }
-keep class top.xjunz.tasker.bridge.PrivilegedUiAutomatorBridge { *; }

# === Reflection: ShizukuAutomatorService Typeface ===
-keepclassmembers class android.graphics.Typeface {
    setSystemFontMap(...);
}

# === Reflection: A11yAutoEnabler / MediaProjectionScreenshot (Shizuku.newProcess) ===
-keepclassmembers class rikka.shizuku.Shizuku {
    private static java.lang.Process newProcess(java.lang.String[], java.lang.String[], java.lang.String);
}

# === Reflection: StableNodeInfo (Class.forName for UI class names) ===
-keep class top.xjunz.tasker.task.inspector.StableNodeInfo { *; }

# === Reflection: ReflectionUtil (generic reflection helper) ===
-keep class top.xjunz.tasker.util.ReflectionUtil { *; }

# === Reflection: ViewBinding in Fragments/Adapters ===
-keepclassmembers class * implements androidx.viewbinding.ViewBinding {
    public static *** inflate(...);
}
-keep class top.xjunz.tasker.ui.base.** { *; }

# === Reflection: FloatingInspectorOverlay ===
-keep class top.xjunz.tasker.task.inspector.overlay.FloatingInspectorOverlay{
 *;
}
-keep class * extends top.xjunz.tasker.task.inspector.overlay.FloatingInspectorOverlay{
 *;
}

# === Keep: AppletOptionRegistry subclasses (annotation discovery) ===
-keepclassmembers class * extends top.xjunz.tasker.task.applet.option.registry.AppletOptionRegistry {
    *;
}

# === Keep: All Applet classes (instructions/actions/criteria/flows) ===
# These are serialized/deserialized by class name and discovered via reflection
-keep class top.xjunz.tasker.engine.applet.** { *; }
-keep class top.xjunz.tasker.task.applet.** { *; }

# === Keep: Applet subclasses in engine (Action, Criterion, Flow) ===
-keep class top.xjunz.tasker.engine.applet.action.** { *; }
-keep class top.xjunz.tasker.engine.applet.criterion.** { *; }
-keep class top.xjunz.tasker.engine.applet.base.** { *; }
-keep class top.xjunz.tasker.engine.applet.ref.** { *; }

# === Keep: Preferences (field reflection) ===
-keep class top.xjunz.tasker.Preferences{
   *;
}

# === Keep: PremiumContext (reflection access) ===
-keepclassmembers,allowobfuscation class top.xjunz.tasker.premium.PremiumContext {
    *;
}

# === Keep: AndroidX PopupMenu (reflection access) ===
-keepclassmembers class androidx.appcompat.widget.PopupMenu {
    ** getMenuListView();
}

# === Kotlinx Serialization ===
# Keep `Companion` object fields of serializable classes.
-if @kotlinx.serialization.Serializable class **
-keepclassmembers class <1> {
    static <1>$Companion Companion;
}
# Keep `serializer()` on companion objects (both default and named).
-if @kotlinx.serialization.Serializable class ** {
    static **$* *;
}
-keepclassmembers class <2>$<3> {
    kotlinx.serialization.KSerializer serializer(...);
}
# Keep `INSTANCE.serializer()` of serializable objects.
-if @kotlinx.serialization.Serializable class ** {
    public static ** INSTANCE;
}
-keepclassmembers class <1> {
    public static <1> INSTANCE;
    kotlinx.serialization.KSerializer serializer(...);
}
# @Serializable and @Polymorphic are used at runtime for polymorphic serialization.
-keepattributes RuntimeVisibleAnnotations,AnnotationDefault
-dontnote kotlinx.serialization.**
# Named companion serializers
-if @kotlinx.serialization.Serializable class
top.xjunz.tasker.engine.dto.XTaskDTO
{
    static **$* *;
}
-keepnames class <1>$$serializer {
    static <1>$$serializer INSTANCE;
}

# === JNI: native methods ===
-keepclasseswithmembernames class * {
    native <methods>;
}

# === Keep: JNI-bound utility classes ===
-keep class top.bogey.touch_tool_pro.utils.DisplayUtils { *; }
-keep class top.bogey.touch_tool_pro.utils.MatchResult { *; }
