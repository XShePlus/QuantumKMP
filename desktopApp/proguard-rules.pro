# ─── Ktor (ServiceLoader + 反射) ───────────────────────────────
# Ktor 用 ServiceLoader 注册 engine / serializer，没法静态分析
-keep class io.ktor.** { *; }
-keepclassmembers class io.ktor.** { *; }
-keep,allowobfuscation,allowshrinking interface retrofit2.Call
-keep,allowobfuscation,allowshrinking class retrofit2.Response

# kotlinx.serialization
-keepattributes *Annotation*, InnerClasses
-dontnote kotlinx.serialization.AnnotationsKt
-keepclassmembers class **$$serializer { *; }
-keepclasseswithmembers class * {
    kotlinx.serialization.KSerializer serializer(...);
}

# 协程
-keepclassmembers class kotlinx.coroutines.** { *; }
-keep class kotlin.coroutines.SafeContinuation
-dontwarn kotlinx.coroutines.**

# Slf4j
-dontwarn org.slf4j.**
