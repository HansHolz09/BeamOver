# Instead of proguard-android-optimize.txt, which also keeps every getter and setter of every View for property
# animations and layout files. BeamOver has neither.
-allowaccessmodification
-keepattributes *Annotation*, InnerClasses, EnclosingMethod, Signature
-keepclasseswithmembernames,includedescriptorclasses class * { native <methods>; }
# Read by the system by name.
-keepclassmembers class * implements android.os.Parcelable { public static final ** CREATOR; }
# Enums in saved state (the open settings page) come back through valueOf(), which R8 cannot see.
-keepclassmembers enum * { public static **[] values(); public static ** valueOf(java.lang.String); }

# Only foldables have them.
-dontwarn androidx.window.extensions.**
-dontwarn androidx.window.sidecar.**

# The rich editor's HTML parser, not optimized: R8 9.5.29 takes the handler that its builder starts with for null,
# which crashes with the first formatted text.
-keep,allowshrinking,allowobfuscation class com.mohamedrejeb.ksoup.html.** { *; }

# The compiler has already checked these for Kotlin callers. What "!!" does (checkNotNull) stays.
-assumenosideeffects class kotlin.jvm.internal.Intrinsics {
    static void checkNotNullParameter(java.lang.Object, java.lang.String);
    static void checkNotNullExpressionValue(java.lang.Object, java.lang.String);
}
