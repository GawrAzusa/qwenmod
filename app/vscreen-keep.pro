# MOD 3.4.3: 后台虚拟屏（Shizuku shell-uid UserService）反射路径保活
# Shizuku AAR 自带 consumer 规则只保 moe.shizuku.api.BinderContainer，
# 而 VirtualScreenManager 的 logcat 自诊断反射调用 Shizuku 私有 newProcess，
# UserService 双构造器由 Shizuku 按类名反射实例化，均不能被 R8 改名/删除。
-keep class rikka.shizuku.** { *; }
-dontwarn rikka.shizuku.**
-keep class moe.shizuku.** { *; }
-dontwarn moe.shizuku.**
-keep class me.rerere.rikkahub.vscreen.** { *; }
-dontwarn me.rerere.rikkahub.vscreen.**
# MOD r18.9: shizuku_shell 的 shell-uid UserService 类与 AIDL 接口（Shizuku 按类名反射实例化）
-keep class me.rerere.rikkahub.service.ShizukuShellUserService { *; }
-keep class me.rerere.rikkahub.service.IShizukuShell { *; }
-keep class me.rerere.rikkahub.service.IShizukuShell$Stub { *; }
-keep class me.rerere.rikkahub.service.IShizukuShell$Stub$Proxy { *; }