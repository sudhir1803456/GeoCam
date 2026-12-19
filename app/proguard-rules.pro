# --- osmdroid (MapView, tile providers, reflection) ---
-keep class org.osmdroid.** { *; }
-dontwarn org.osmdroid.**

# --- CameraX (JNI & internal reflection) ---
-keep class androidx.camera.** { *; }
-dontwarn androidx.camera.**

# --- JSON Serialization (Gson / Moshi / Kotlinx Serialization) ---
# Keep your app's data models so field names aren't obfuscated in SharedPreferences JSON
-keep class com.example.gpsmapcamera.model.** { *; }
-keepclassmembers class * {
    @com.google.gson.annotations.SerializedName <fields>;
}
-dontwarn com.google.gson.**

# --- Google Play Services Location (if used) ---
-keep class com.google.android.gms.location.** { *; }
-dontwarn com.google.android.gms.**

# --- Keep line numbers for readable release crash stack traces ---
-keepattributes SourceFile,LineNumberTable
-renamesourcefileattribute SourceFile