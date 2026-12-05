# SPDX-License-Identifier: MPL-2.0
# Keep rules for the Exact app's release build (patch 0001, ORG_GRADLE_PROJECT_extraProguard):
# JNA and the generated UniFFI bindings are reached through reflection.
-keep class com.sun.jna.** { *; }
-keep class * implements com.sun.jna.** { *; }
-keep class io.github.dropumi.ffi.** { *; }
-dontwarn java.awt.**
