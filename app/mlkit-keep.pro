# MOD r16.1: ML Kit 通过 AndroidManifest meta-data + 反射实例化 ComponentRegistrar。
# R8 会删掉这些注册器的无参构造，导致 MlKitContext 初始化时发现不到 TextRegistrar，
# TextRecognition.getClient() 内部取不到 zzo 实例，在 CompanionDanmakuService.onCreate() 空指针闪退。
-keep class * implements com.google.firebase.components.ComponentRegistrar {
    <init>();
    *;
}
-keep class com.google.mlkit.** { *; }
-keep class com.google.android.gms.internal.mlkit_vision_text_common.** { *; }
-keep class com.google.android.gms.internal.mlkit_vision_text_bundled_common.** { *; }