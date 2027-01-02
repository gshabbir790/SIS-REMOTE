# Preserve annotations and metadata
-keepattributes *Annotation*
-keepattributes Signature
-keepattributes InnerClasses
-keepattributes EnclosingMethod

# Preserve accessibility service (manifest-declared; this also lets the app's own
# classes be reached from it, so the rest of the app no longer needs a blanket keep)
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

# pdfbox-android: only PDF loading + text extraction is used (see StudentList.kt).
# A blanket "-keep com.tom_roush.** { *; }" was keeping the entire library unshrunk
# (including unused font/JP2/image code), which is the main thing likely bloating
# the APK. Keep just the entry points actually called, plus anything they touch
# through resource/font loading, and let R8 shrink the rest.
-keep class com.tom_roush.pdfbox.android.PDFBoxResourceLoader { *; }
-keep class com.tom_roush.pdfbox.pdmodel.** { *; }
-keep class com.tom_roush.pdfbox.text.** { *; }
-keep class com.tom_roush.pdfbox.pdfparser.** { *; }
-keep class com.tom_roush.pdfbox.cos.** { *; }
-keep class com.tom_roush.fontbox.** { *; }
-dontwarn com.tom_roush.**
-dontwarn com.gemalto.jp2.**
