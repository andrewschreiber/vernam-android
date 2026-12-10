# JNA finds classes, fields and callbacks by reflection, and UniFFI's generated
# bindings declare Structure subclasses and Callback interfaces that it reaches that way.
-keep class com.sun.jna.** { *; }
-keepclassmembers class * extends com.sun.jna.** { public *; }
-keep class chat.vernam.ffi.** { *; }
-dontwarn java.awt.**
