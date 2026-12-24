# Preserve ONNX Runtime Android JNI methods and classes accessed from native code
-keepclasseswithmembernames,includedescriptorclasses class ai.onnxruntime.** {
    native <methods>;
}
-keep class ai.onnxruntime.OrtEnvironment { *; }
-keep class ai.onnxruntime.OrtSession { *; }
-keep class ai.onnxruntime.OrtSession$* { *; }
-keep class ai.onnxruntime.OnnxTensor { *; }
-keep class ai.onnxruntime.OnnxTensorLike { *; }
-keep class ai.onnxruntime.OnnxValue { *; }
-keep class ai.onnxruntime.OnnxJavaType { *; }
-keep class ai.onnxruntime.OnnxMap { *; }
-keep class ai.onnxruntime.OnnxSequence { *; }
-keep class ai.onnxruntime.OnnxSparseTensor { *; }
-keep class ai.onnxruntime.OnnxSparseTensor$* { *; }
-keep class ai.onnxruntime.TensorInfo { *; }
-keep class ai.onnxruntime.MapInfo { *; }
-keep class ai.onnxruntime.SequenceInfo { *; }
-keep class ai.onnxruntime.NodeInfo { *; }
-keep class ai.onnxruntime.OrtException { *; }
-keep class ai.onnxruntime.OrtException$* { *; }
-keep class ai.onnxruntime.OrtAllocator { *; }
-keep class ai.onnxruntime.OrtProvider { *; }
-keep class ai.onnxruntime.OrtLoggingLevel { *; }
-keep class ai.onnxruntime.OrtUtil { *; }
-dontwarn ai.onnxruntime.**

# PdfBox-Android consumer rules already keep SecurityHandler and documentinterchange; keep only
# resource-loading / optional-missing-dependency warnings clean.
-keep class com.tom_roush.pdfbox.android.PDFBoxResourceLoader { *; }
-dontwarn org.bouncycastle.**
-dontwarn java.awt.**
-dontwarn javax.imageio.**
-dontwarn com.gemalto.jp2.**

# Room ships consumer rules for its runtime; keep only app entities, DAOs, projections, and converters.
-dontwarn androidx.room.**
-keep @androidx.room.Entity class com.example.data.** { *; }
-keep @androidx.room.Dao interface com.example.data.** { *; }
-keepclassmembers class * extends androidx.room.RoomDatabase {
    <init>();
}
-keep class com.example.data.AppDatabase_Impl { *; }
-keep class com.example.data.DocumentSummary { *; }
-keep class com.example.data.DocumentContentRefs { *; }
-keep class com.example.data.DocumentTypeConverters { *; }
-keep enum com.example.data.DocumentFileType { *; }
-keep enum com.example.engine.text.VoiceRole { *; }
-keep enum com.example.engine.text.ScriptType { *; }
-keep enum com.example.engine.text.ReadingStyle { *; }
-keep enum com.example.ui.theme.AppThemeMode { *; }

# Jsoup & Readability4J need no whole-package keeps; silence optional SLF4J warning.
-dontwarn org.slf4j.**

# RevenueCat Purchases ships its own consumer ProGuard rules.
-dontwarn com.revenuecat.purchases.**
-dontwarn com.amazon.device.iap.**
