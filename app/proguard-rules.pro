# Preserve line numbers and generics for clean crash stack traces and coroutines
-keepattributes SourceFile,LineNumberTable
-keepattributes Signature,InnerClasses,EnclosingMethod

# Keep Android entry points and reflection-sensitive data models
-keep class com.niooon.opencode.MainActivity { *; }
-keep class com.niooon.opencode.RuntimeService { *; }
-keep class com.niooon.opencode.RootfsDownloader$ReleaseAsset { *; }
-keep class com.niooon.opencode.UpdateChecker$Result$* { *; }
-keep class com.niooon.opencode.ComponentManifest$* { *; }

# Keep Apache Commons Compress classes and ignore optional codecs not bundled in APK
-keep class org.apache.commons.compress.archivers.tar.** { *; }
-keep class org.apache.commons.compress.compressors.gzip.** { *; }
-dontwarn org.apache.commons.compress.**
-dontwarn java.nio.file.**
-dontwarn javax.lang.model.**
-dontwarn com.github.luben.zstd.**
-dontwarn org.tukaani.xz.**
-dontwarn org.brotli.**
-dontwarn org.slf4j.**
