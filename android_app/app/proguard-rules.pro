-keepattributes *Annotation*, Signature, InnerClasses, EnclosingMethod
-keep @kotlinx.serialization.Serializable class com.meowvd.studio.** { *; }
-keepclassmembers @kotlinx.serialization.Serializable class com.meowvd.studio.** {
    static ** Companion;
    kotlinx.serialization.KSerializer serializer(...);
}
-keep class io.ktor.server.cio.** { *; }
-keep class com.meowvd.studio.hook.HookBridge { *; }
-keep class com.meowvd.studio.service.MeowShellService { *; }
-keep class com.meowvd.studio.IMeowShellService$** { *; }
-dontwarn org.slf4j.**
-dontwarn java.lang.management.**
-dontwarn de.robv.android.xposed.**
