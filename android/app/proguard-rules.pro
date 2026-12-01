# Release shrinking (R8). Only what is reached by name from outside the Java code needs a rule.

# OpenVPN3 Core bindings (SWIG): libovpn3.so binds the native methods of ovpncliJNI by
# name, looks up classes and the SwigDirector_* callbacks by name, and detects overridden
# director methods with GetMethodID on the subclass, so names and signatures must stay.
-keep class net.openvpn.ovpn3.** { *; }
-keepclassmembers class * extends net.openvpn.ovpn3.ClientAPI_OpenVPNClient { *; }
-keepclassmembers class * extends net.openvpn.ovpn3.ClientAPI_TunBuilderBase { *; }
-keepclassmembers class * extends net.openvpn.ovpn3.ClientAPI_ExternalPKIBase { *; }

# Crash stack traces stay readable with the mapping file (build/outputs/mapping/release).
-keepattributes SourceFile,LineNumberTable
-renamesourcefileattribute SourceFile
