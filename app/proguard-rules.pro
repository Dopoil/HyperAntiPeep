# Keep Xposed module entry, Hookers, and libxposed service/provider classes
-keep class io.github.hyperantipeep.xposed.HookEntry { *; }
-keep class * implements io.github.libxposed.api.XposedInterface$Hooker { *; }
-keep class io.github.libxposed.** { *; }

# Preserve framework callback overrides on compileOnly hidden API FaceManager$AuthenticationCallback
-keep class * extends android.hardware.face.FaceManager$AuthenticationCallback {
    public void onAuthenticationSucceeded(...);
    public void onAuthenticationFailed();
    public void onAuthenticationError(int, java.lang.CharSequence);
    public void onAuthenticationHelp(int, java.lang.CharSequence);
    public void onAuthenticationAcquired(int);
}

-dontwarn io.github.libxposed.**
-dontwarn android.hardware.face.**
-dontwarn android.hardware.biometrics.**
