# Apple's MusicKit is already obfuscated and drives its native player through JavaCPP, which
# finds classes, fields and methods from native code by name: shrinking either breaks playback.
-keep class com.apple.android.** { *; }
-keep interface com.apple.android.** { *; }
-keep class org.bytedeco.** { *; }
-keepclasseswithmembernames class * { native <methods>; }
# JavaCPP's desktop-only helpers (JMX, Maven plugin) never load on Android.
-dontwarn java.lang.management.**
-dontwarn javax.management.**
-dontwarn org.apache.maven.**
# JavaCPP picks the native library to load from class annotations (@Platform), so keep them.
-keepattributes *Annotation*,Signature,InnerClasses,EnclosingMethod,Exceptions
