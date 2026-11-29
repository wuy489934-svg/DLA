# 性能包：保留 JS Bridge、Shizuku 反射与 Agent 运行时，避免 R8 改掉反射目标
-keep class com.example.chatdemo.** { *; }
-keep class rikka.shizuku.** { *; }
-keep class dev.rikka.shizuku.** { *; }
-keep class moe.shizuku.** { *; }
-keepclassmembers class * {
    @android.webkit.JavascriptInterface <methods>;
}
-keepattributes *Annotation*
-dontwarn rikka.shizuku.**
-dontwarn dev.rikka.shizuku.**

# JGit / MINA sshd：大量反射、ServiceLoader 与可选依赖（BouncyCastle、javax.naming 等）
-keep class org.eclipse.jgit.** { *; }
-dontwarn org.eclipse.jgit.**
-keep class org.apache.sshd.** { *; }
-dontwarn org.apache.sshd.**
-keep class org.slf4j.** { *; }
-dontwarn org.slf4j.**
-dontwarn javax.naming.**
-dontwarn org.bouncycastle.**
-dontwarn org.ietf.jgss.**
-dontwarn java.awt.**
-dontwarn javax.security.auth.**
-dontwarn org.apache.commons.**
-dontwarn org.osgi.**
-keep class org.eclipse.jgit.transport.** { *; }
-keep class org.apache.sshd.common.util.security.** { *; }
-keepclassmembers class * implements org.slf4j.spi.SLF4JServiceProvider { *; }
-keepnames class * implements org.slf4j.spi.SLF4JServiceProvider
