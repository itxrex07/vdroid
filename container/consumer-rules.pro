# Consumer ProGuard/R8 rules for com.ark.vdroid:container

# Public SDK API
-keep class com.ark.vdroid.container.** { *; }

# JNI entrypoint bound to native vdroid_io (Java_com_ark_vdroid_waxmoon_engine_DexWaxmoonEngine_nativeInit)
-keep class com.ark.vdroid.waxmoon.engine.DexWaxmoonEngine {
    native <methods>;
    private static int nativeInit(java.lang.Class, java.lang.String);
}

# Runtime compatibility & signature-spoof reflection targets
-keep class com.ark.vdroid.waxmoon.engine.GmsSignatureSpoof { *; }
-keep class com.ark.vdroid.waxmoon.engine.ProxyGuestCompat { *; }

# Manifest-declared proxy/admin/analyze components
-keep class org.waxmoon.play.** { *; }
