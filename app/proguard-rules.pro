# sherpa-onnx: JNI reads config objects by field name.
-keep class com.k2fsa.sherpa.onnx.** { *; }
# LiteRT-LM: JNI bridge.
-keep class com.google.ai.edge.litertlm.** { *; }
-dontwarn com.google.ai.edge.litertlm.**
# commons-compress optional codecs we never use.
-dontwarn org.apache.commons.compress.**
-dontwarn org.tukaani.xz.**
-dontwarn com.github.luben.zstd.**
-dontwarn org.brotli.dec.**
-dontwarn org.objectweb.asm.**
-dontwarn org.osgi.**
