# Preserve JNI native bindings for sherpa-onnx offline speech synthesis
-keep class com.k2fsa.sherpa.onnx.** { *; }
-dontwarn com.k2fsa.sherpa.onnx.**

# Preserve PdfBox-Android and shaded FontBox rendering/extraction classes
-keep class com.tom_roush.pdfbox.** { *; }
-keep class com.tom_roush.fontbox.** { *; }
-dontwarn org.bouncycastle.**
-dontwarn java.awt.**
-dontwarn javax.imageio.**

# Preserve Room database runtime, annotations, entities, enums, and generated implementations
-keep class androidx.room.** { *; }
-dontwarn androidx.room.**
-keep @androidx.room.Entity class com.example.data.** { *; }
-keepclassmembers class * extends androidx.room.RoomDatabase {
    <init>();
}
-keep class com.example.data.AppDatabase_Impl { *; }
-keep enum com.example.data.DocumentFileType { *; }

