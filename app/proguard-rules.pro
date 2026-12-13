# R8 rules of the release APK.
#
# R8 removes library code that the app never reaches. The code of the app itself stays whole and
# keeps its names: the LSPosed hook, the detector loader, the store and the journal find classes of
# the app by name, and a stack trace from a release build must read like one from a debug build.

-dontobfuscate
-keepattributes Signature,InnerClasses,EnclosingMethod,Exceptions,*Annotation*,SourceFile,LineNumberTable
-keep class kotlin.Metadata { *; }

# The app, every module of it and the generated contract classes.
-keep class dev.nightjar.mast.** { *; }
-keep interface dev.nightjar.mast.** { *; }
-keep enum dev.nightjar.mast.** { *; }
# The contract classes are in their own package. Keeping them also keeps their inner class
# attributes, so a nested contract enum has the same simple name as in a debug build. The analyzer
# loader does not depend on that name: it takes each enum prefix from the constant names.
-keep class nightjar.contract.v1.** { *; }
-keep enum nightjar.contract.v1.** { *; }

# Libraries whose native code calls back into Java by class, method and field name.
# The release APK scan reads who refers to the HTTP client by class name. R8 must not merge these
# classes with classes of other packages; unused ones are still removed.
-keep,allowshrinking class okhttp3.** { *; }
-keep,allowshrinking class okio.** { *; }
-keep class net.zetetic.database.** { *; }
-keep class org.maplibre.android.** { *; }
-keep class org.maplibre.geojson.** { *; }

# Wire messages: the runtime reads adapters and fields of generated classes by name.
-keep class com.squareup.wire.** { *; }
-keepclassmembers class * extends com.squareup.wire.Message { *; }

# Protobuf lite messages inside the key store library read their own fields by name.
-keepclassmembers class * extends com.google.protobuf.GeneratedMessageLite { <fields>; }
-keepclassmembers class * extends com.google.crypto.tink.shaded.protobuf.GeneratedMessageLite { <fields>; }

# Classes that exist only on the phone: the Xposed API and hidden framework classes. The app
# compiles against stubs of them and the stubs stay out of the APK.
-dontwarn de.robv.android.xposed.**
-dontwarn android.hardware.gnss.**
-dontwarn android.hardware.radio.**
-dontwarn com.android.ims.**
-dontwarn com.android.internal.**
-dontwarn com.android.server.**
