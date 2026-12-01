# Zero Voice ProGuard / R8 Rules
# Keep JNI native signatures and Android system-instantiated components intact.

-keepclasseswithmembernames class com.tanmaydatta.zerovoice.engine.WhistleEngine {
    native <methods>;
}

-keep class com.tanmaydatta.zerovoice.engine.WhistleEngine {
    *;
}

-keep class com.tanmaydatta.zerovoice.ime.ZeroVoiceIMEService {
    *;
}

-keep class com.tanmaydatta.zerovoice.ZeroVoiceApplication {
    *;
}

-keep class com.tanmaydatta.zerovoice.ui.VoicePulseView {
    public <init>(android.content.Context);
    public <init>(android.content.Context, android.util.AttributeSet);
    public <init>(android.content.Context, android.util.AttributeSet, int);
}

# Preserve coroutine exception handling & stack traces cleanly
-keepnames class kotlinx.coroutines.internal.MainDispatcherFactory {}
-keepnames class kotlinx.coroutines.CoroutineExceptionHandler {}
-dontwarn kotlinx.coroutines.**
