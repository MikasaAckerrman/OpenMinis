# Tink references errorprone annotations that aren't shipped at runtime
-dontwarn com.google.errorprone.annotations.**

# [W3 Phase B] JNI bridge: the Rust symbol names
# (Java_com_openminis_app_nativecore_MinisCore_*) bind the class and method
# names — minification must not rename either side of the seam. @Keep already
# emits keep rules, this pins it explicitly (B2).
-keep class com.openminis.app.nativecore.MinisCore { *; }
