# MediaPipe Tasks Vision (ImageSegmenter JNI & solution graph options)
-keep class com.google.mediapipe.** { *; }
-dontwarn com.google.mediapipe.**
-keep class com.google.protobuf.** { *; }
-dontwarn com.google.protobuf.**
-keep class com.google.common.flogger.** { *; }
-dontwarn com.google.common.flogger.**

# AppFunctions generated service, inventory, and serializable models
-keep class info.chikoski.pixelfray.appfunctions.PixelfrayAppFunctionService { *; }
-keep class info.chikoski.pixelfray.appfunctions.** implements androidx.appfunctions.internal.AppFunctionInventory { *; }
-keep @androidx.appfunctions.AppFunctionSerializable class info.chikoski.pixelfray.appfunctions.** { *; }
