package com.openminis.app.nativecore;

/**
 * Java twin of MinisCore.kt's {@code external} declarations: the same fully
 * qualified name and the same method names, because the JNI symbols in
 * jni_glue.rs are bound to exactly those. It exists so the real .so can be
 * driven from a plain JVM in CI without an Android build — the APK uses the
 * Kotlin object, never this class.
 */
public final class MinisCore {
    public MinisCore() {}

    public native byte[] nativeParseSse(byte[] payload);

    public native byte[] nativeRenderBody(byte[] header, byte[] messages);

    /** [P5-context-native] JSON protocol: op + request bytes → response bytes. */
    public native byte[] nativeContextOp(int op, byte[] input);

    /** Debug builds only (jni_glue.rs {@code nativePanicForTest}). */
    public native byte[] nativePanicForTest();
}
