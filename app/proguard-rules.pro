# Keep this file narrow. Android manifest components are kept by the Android
# Gradle Plugin, and the app calls its Kotlin Serialization serializers
# directly, so package-wide keep rules would only reduce R8 optimization.

# JNI bridge and callback invoked from libpiko_ffmpeg_audio.so via GetMethodID.
-keepclasseswithmembernames,includedescriptorclasses class dev.piko.ui.screens.player.AndroidFfmpegAudioBridge {
    native <methods>;
}
-keep interface dev.piko.ui.screens.player.AndroidFfmpegAudioBridge$IoCallback {
    int readAt(long, byte[], int);
}
-keepclassmembers class * implements dev.piko.ui.screens.player.AndroidFfmpegAudioBridge$IoCallback {
    int readAt(long, byte[], int);
}
