# Nearbox has no reflection-based code; keep line numbers for readable crash reports.
-keepattributes SourceFile,LineNumberTable
-dontwarn javax.annotation.**

# MediaPipe (gesture sharing): its C++ side finds Java classes, fields and callback methods by name,
# which R8 can't see, so nothing of it may be renamed or removed.
-keepattributes *Annotation*,Signature,InnerClasses,EnclosingMethod,Exceptions
-keep class com.google.mediapipe.** { *; }
-keep interface com.google.mediapipe.** { *; }
-keep class * implements com.google.mediapipe.framework.PacketCallback { *; }
-keep class * implements com.google.mediapipe.framework.PacketListCallback { *; }
-keep class * implements com.google.mediapipe.framework.PacketWithHeaderCallback { *; }
-keep class com.google.protobuf.** { *; }
-keep class com.google.android.datatransport.** { *; }
# MediaPipe logs with Flogger, which finds its backend by class name. With Flogger renamed, MediaPipe's
# Graph class fails to load ("NoClassDefFoundError: com.google.mediapipe.framework.Graph").
-keep class com.google.common.flogger.** { *; }
-dontwarn com.google.common.flogger.**
-dontwarn com.google.mediapipe.**
-dontwarn com.google.protobuf.**
-dontwarn com.google.auto.value.**
# Annotation-processor code shipped inside MediaPipe's jars; never runs on the phone.
-dontwarn javax.lang.model.**
-dontwarn autovalue.shaded.**
-dontwarn com.google.auto.**
