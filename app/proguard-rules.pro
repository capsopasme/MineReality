# libbox（gomobile 生成）通过 JNI 按类名/方法名回调，不能混淆或裁剪。
-keep class go.** { *; }
-keep class io.nekohasekai.libbox.** { *; }
-keepclassmembers class * implements io.nekohasekai.libbox.** { *; }
