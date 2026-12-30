-keepattributes Signature,InnerClasses,EnclosingMethod
# JLaTeXMath 0.2.0 loads named XML/font resources and reflects macro methods.
# Its published AAR has no consumer rules; preserve the reflected engine.
-keep class org.scilab.forge.jlatexmath.** { *; }
# 281: a release build drops debug, verbose and info logs entirely, so nothing a developer wrote for logcat reaches a
# release APK. Warnings stay, and each one names the exception class only (see releaseLogCause), never its message.
-assumenosideeffects class android.util.Log {
    public static *** d(...);
    public static *** v(...);
    public static *** i(...);
}
# The three return an int, and androidx.core.telecom's CallSessionLegacy returns that value out of a suspend lambda, which
# pins the call: a result it must hand back cannot be assumed away. A constant result lets R8 drop both the call and it.
-assumevalues class android.util.Log {
    public static int d(...) return 0;
    public static int v(...) return 0;
    public static int i(...) return 0;
}
