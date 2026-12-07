# commons-compress references optional codecs we don't ship
-dontwarn org.apache.commons.compress.**
-dontwarn com.github.luben.zstd.**
-dontwarn org.brotli.dec.**
-dontwarn org.tukaani.xz.**
-dontwarn org.objectweb.asm.**
-keep class org.apache.commons.compress.archivers.tar.** { *; }
