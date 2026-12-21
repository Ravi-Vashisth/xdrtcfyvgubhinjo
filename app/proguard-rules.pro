# Preserve JNI native bindings for sherpa-onnx offline speech synthesis
-keep class com.k2fsa.sherpa.onnx.** { *; }
-dontwarn com.k2fsa.sherpa.onnx.**

# Preserve PdfBox-Android and shaded FontBox rendering/extraction classes
-keep class com.tom_roush.pdfbox.** { *; }
-keep class com.tom_roush.fontbox.** { *; }
-dontwarn org.bouncycastle.**
-dontwarn java.awt.**
-dontwarn javax.imageio.**
-dontwarn com.gemalto.jp2.**

# Preserve Room database runtime, annotations, entities, DAOs, enums, and generated implementations
-keep class androidx.room.** { *; }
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

# Preserve Jsoup and Readability4J web article extraction classes
-keep class org.jsoup.** { *; }
-dontwarn org.jsoup.**
-keep class net.dankito.readability4j.** { *; }
-dontwarn net.dankito.readability4j.**
-dontwarn org.slf4j.**

# Preserve RevenueCat Purchases SDK classes and models
-keep class com.revenuecat.purchases.** { *; }
-dontwarn com.revenuecat.purchases.**
-dontwarn com.amazon.device.iap.**
