# Keep Termux terminal emulator/view classes
-keep class com.termux.terminal.** { *; }
-keep class com.termux.view.** { *; }

# Keep Sora Editor classes
-keep class io.github.rosemoe.sora.** { *; }
-dontwarn kotlin.Cloneable$DefaultImpls

# Keep Vico chart classes
-keep class com.patrykandpatrick.vico.** { *; }

# Keep Room entities & generated implementations
-keep class * extends androidx.room.RoomDatabase
-keep @androidx.room.Entity class * { *; }

# Keep ZXing QR capture activity
-keep class com.journeyapps.barcodescanner.** { *; }

# Keep protocol models
-keep class com.vpsdeck.controller.core.proto.** { *; }

# Strip debug logs in release
-assumenosideeffects class android.util.Log {
    public static int d(...);
    public static int v(...);
}
