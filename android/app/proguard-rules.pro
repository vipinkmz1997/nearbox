# Nearbox has no reflection-based code; keep line numbers for readable crash reports.
-keepattributes SourceFile,LineNumberTable
-dontwarn javax.annotation.**

# MediaPipe (gesture sharing) loads its native code and options through JNI and protobuf.
-keep class com.google.mediapipe.** { *; }
-keep class com.google.protobuf.** { *; }
-dontwarn com.google.mediapipe.**
-dontwarn com.google.protobuf.**
-dontwarn com.google.auto.value.**
# Annotation-processor code shipped inside MediaPipe's jars; never runs on the phone.
-dontwarn javax.lang.model.**
-dontwarn autovalue.shaded.**
-dontwarn com.google.auto.**
