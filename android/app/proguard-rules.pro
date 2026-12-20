# Keep generic signatures and annotations required by Gson
-keepattributes Signature
-keepattributes *Annotation*
-keepattributes EnclosingMethod
-keepattributes InnerClasses

# Keep all Gson-serialized data models (wire protocol + local store)
-keep class dev.valise.android.sync.** { *; }
-keep class dev.valise.android.crypto.** { *; }
-keep class dev.valise.android.network.DiscoveredLanPeer { *; }

# Keep Gson TypeToken subclasses
-keep class com.google.gson.reflect.TypeToken { *; }
-keep class * extends com.google.gson.reflect.TypeToken
-keep public class * implements java.lang.reflect.Type

# Keep JNA & UniFFI Rust FFI bindings and callback interfaces
-keep class com.sun.jna.** { *; }
-keep class * implements com.sun.jna.** { *; }
-keep class uniffi.valise_uniffi.** { *; }
-dontwarn java.awt.**
-dontwarn com.sun.jna.**
