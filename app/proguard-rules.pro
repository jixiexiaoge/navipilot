# Dependencies supply their own consumer rules. Do not keep entire app/library packages.
-keepattributes Signature,InnerClasses,EnclosingMethod,*Annotation*,SourceFile,LineNumberTable
-renamesourcefileattribute SourceFile

# Tink references these static-analysis annotations, not runtime dependencies.
-dontwarn com.google.errorprone.annotations.CanIgnoreReturnValue
-dontwarn com.google.errorprone.annotations.CheckReturnValue
-dontwarn com.google.errorprone.annotations.Immutable
-dontwarn com.google.errorprone.annotations.RestrictedApi

# Shizuku creates this non-manifest entry point through reflection.
-keep class com.navipilot.amap2tesla.privileged.PrivilegedDisplayService {
    public <init>();
}
-keep class com.navipilot.amap2tesla.privileged.PrivilegedDaemonHost {
    public static void main(java.lang.String[]);
    *;
}
-keep class com.navipilot.amap2tesla.privileged.PrivilegedBridgeProvider { *; }
-keep interface com.navipilot.amap2tesla.privileged.IPrivilegedDisplayService { *; }
-keep class com.navipilot.amap2tesla.privileged.IPrivilegedDisplayService$Stub { *; }
-keep class com.navipilot.amap2tesla.privileged.IPrivilegedDisplayService$Stub$Proxy { *; }
-keep class com.navipilot.amap2tesla.privileged.PrivilegedContract { *; }
-keep class com.navipilot.amap2tesla.privileged.PrivilegedGuardKt { *; }

# Preserve generated methods of this unusually large data class to avoid ART VerifyError.
# Its class/member names may still be obfuscated; JSON contracts use explicit keys.
-keep,allowobfuscation class com.jixiexiaoge.drivingassist.CarrotManFields {
    *;
}

# ── Shizuku UserService（8877 引擎 logcat）──────────────────────────────
# 这类服务由 Shizuku 在**另一个进程**里按类名加载（UserServiceArgs 携带 className），
# 并且要能反射实例化。混淆/重打包后虽然同 APK 内仍可能解析成功，但一旦名字与
# AIDL Stub 的期望不一致就会静默失败（只表现为"未授权"），排查成本极高。
-keep class com.navipilot.amap2tesla.privileged.PrivilegedLogcatService { *; }
-keep interface com.navipilot.amap2tesla.privileged.IPrivilegedLogcatService { *; }
-keep class com.navipilot.amap2tesla.privileged.IPrivilegedLogcatService$Stub { *; }
-keep class com.navipilot.amap2tesla.privileged.IPrivilegedLogcatService$Stub$Proxy { *; }

# ── zstd-jni（2026-11-29）──────────────────────────────────────────
# `libzstd-jni-*.so` 的 C 层通过 JNI 按**类名/字段名**查找 Java 侧对象，
# 而 zstd-jni 的 AAR **不带 consumer rules**（已核对：AAR 内只有 classes.jar 与 jni/*.so，
# 没有 proguard.txt）。R8 一旦改名/裁掉 ZstdInputStream 的字段与构造器，
# 进入回放解压时会直接 SIGABRT / NoSuchFieldError —— 那是 C 层的 abort，
# Kotlin 的 runCatching 完全拦不住，只能靠这条规则挡住。
-keep class com.github.luben.zstd.** { *; }
-dontwarn com.github.luben.zstd.**

# ── commons-compress（历史 .bz2 日志）──────────────────────────────
# 只用到 Bzip2 解压流；它按需探测若干可选编解码器（brotli/xz/zstd 等），
# 这些可选依赖我们没引入，缺它们的告警属预期，不应让 R8 失败。
-dontwarn org.apache.commons.compress.**

# ── 比亚迪高德直连 SOME/IP Binder 契约与服务 ───────────────────────────
-keep class ts.car.someip.sdk.** { *; }
-keep interface ts.car.someip.sdk.** { *; }
-keep class com.jixiexiaoge.drivingassist.bydprobe.BydSomeIpServerService { *; }
-keep class com.jixiexiaoge.drivingassist.bydprobe.BydSomeIpClientService { *; }
