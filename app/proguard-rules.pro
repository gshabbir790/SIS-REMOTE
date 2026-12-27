# Preserve SIS Assistant application classes
# for compatibility with existing remote functionality.
-keep class com.gshabbir.sisassistant.** { *; }

# Preserve annotations and metadata
-keepattributes *Annotation*
-keepattributes Signature
-keepattributes InnerClasses
-keepattributes EnclosingMethod

# Preserve accessibility service
-keep class * extends android.accessibilityservice.AccessibilityService {
    *;
}

# Preserve Android services
-keep class * extends android.app.Service {
    *;
}

# Preserve broadcast receivers
-keep class * extends android.content.BroadcastReceiver {
    *;
}

-keep class com.tom_roush.** { *; }
-dontwarn com.tom_roush.**
-dontwarn com.gemalto.jp2.**
