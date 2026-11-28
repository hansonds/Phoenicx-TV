# Keep the app small: strip logging calls from the release build.
-assumenosideeffects class android.util.Log {
    public static int v(...);
    public static int d(...);
    public static int i(...);
}

# FFmpeg decoder: the native code looks these up by name (FindClass / GetFieldID / RegisterNatives).
-keep class androidx.media3.decoder.ffmpeg.** { *; }
-keep class androidx.media3.decoder.VideoDecoderOutputBuffer { *; }
-keep class androidx.media3.decoder.DecoderOutputBuffer { long timeUs; }
