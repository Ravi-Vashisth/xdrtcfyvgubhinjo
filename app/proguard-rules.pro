# Preserve JNI native bindings for sherpa-onnx offline speech synthesis
-keep class com.k2fsa.sherpa.onnx.** { *; }
-dontwarn com.k2fsa.sherpa.onnx.**

# Preserve PdfBox-Android rendering and font extraction
-keep class com.tom_roush.pdfbox.** { *; }
-dontwarn org.bouncycastle.**
-dontwarn java.awt.**
-dontwarn javax.imageio.**

# Preserve Room database annotations and entity implementations
-keep class androidx.room.** { *; }
-dontwarn androidx.room.**
