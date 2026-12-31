# Strip verbose and debug logging in release builds to prevent information leakage
-assumenosideeffects class android.util.Log {
    public static boolean isLoggable(java.lang.String, int);
    public static int v(...);
    public static int d(...);
    public static int i(...);
}

# Keep annotations & reflection attributes
-keepattributes Signature, InnerClasses, EnclosingMethod
-keepattributes *Annotation*

# Gson
-keep class com.google.gson.** { *; }
-keep class * extends com.google.gson.reflect.TypeToken
-keep class * implements com.google.gson.TypeAdapterFactory
-keep class * implements com.google.gson.JsonSerializer
-keep class * implements com.google.gson.JsonDeserializer

# Keep data models used with serialization (retains fields while allowing logic obfuscation)
-keep @androidx.annotation.Keep class * { *; }
-keepclassmembers class * {
    @androidx.annotation.Keep *;
}
-keepclassmembers class * {
    @com.google.gson.annotations.SerializedName <fields>;
}

-keep class com.noteflowai.app.data.NoteFile { *; }
-keep class com.noteflowai.app.data.AudioRecording { *; }
-keep class com.noteflowai.app.data.chat.ChatMessage { *; }
-keep class com.noteflowai.app.data.chat.ChatSession { *; }
-keep class com.noteflowai.app.data.chat.AiChatModels** { *; }
-keep class com.noteflowai.app.data.memory.model.** { *; }
-keep class com.noteflowai.app.data.importer.Import* { *; }
-keep class com.noteflowai.app.data.document.DocumentMetadata { *; }
-keep class com.noteflowai.app.data.document.ExtractResult { *; }
-keep class com.noteflowai.app.data.settings.AiPreset { *; }
-keep class com.noteflowai.app.data.capture.RawCapture { *; }
-keep class com.noteflowai.app.data.mcp.** { *; }
-keep class com.noteflowai.app.security.** { *; }

# JNI & Native methods
-keepclasseswithmembernames class * {
    native <methods>;
}

# OkHttp
-dontwarn okhttp3.**
-dontwarn okio.**
-keepnames class okhttp3.internal.publicsuffix.PublicSuffixDatabase

# Retrofit
-dontwarn retrofit2.**
-keep class retrofit2.** { *; }
-keepattributes Exceptions

# Google Drive API
-keep class com.google.api.services.drive.** { *; }
-keep class com.google.api.client.** { *; }

# Whisper JNI
-keep class com.noteflowai.app.whisper.** { *; }

# Llama JNI
-keep class com.noteflowai.app.data.LlamaInferenceManager { *; }

# Keep data class members for Gson
-keepclassmembers,allowobfuscation class * {
    @com.google.gson.annotations.SerializedName <fields>;
}

# PdfBox-Android
-keep class org.apache.pdfbox.** { *; }
-dontwarn org.apache.pdfbox.**

# Apache POI (DOCX)
-keep class org.apache.poi.** { *; }
-dontwarn org.apache.poi.**
-keep class org.apache.xmlbeans.** { *; }
-dontwarn org.apache.xmlbeans.**
-keep class org.openxmlformats.** { *; }
-dontwarn org.openxmlformats.**

# Jsoup
-keep class org.jsoup.** { *; }
-dontwarn org.jsoup.**

# Google LiteRT-LM (AI Edge On-Device LLM)
-keep class com.google.ai.edge.litertlm.** { *; }
-dontwarn com.google.ai.edge.litertlm.**

# ONNX Runtime Android (Granite Embeddings & GTE Reranker)
-keep class ai.onnxruntime.** { *; }
-dontwarn ai.onnxruntime.**

# SQLCipher Android (AES-256 Room Database Encryption)
-keep class net.zetetic.database.sqlcipher.** { *; }
-keep class net.zetetic.database.** { *; }
-dontwarn net.zetetic.**

# Optional JVM/desktop classes referenced by PdfBox, Apache POI / Commons Compress, and Apache HttpClient
-dontwarn com.gemalto.jp2.JP2Decoder
-dontwarn com.github.luben.zstd.ZstdInputStream
-dontwarn java.awt.Shape
-dontwarn javax.naming.**
-dontwarn org.ietf.jgss.**
-dontwarn org.osgi.framework.**
-dontwarn org.tukaani.xz.**

