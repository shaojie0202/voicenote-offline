package com.voicenote.offline;

public final class TinyAsrEngine {
    static {
        System.loadLibrary("tinyasr_jni");
    }

    /** Loads zh / en models + paragraph model + language detector. Returns null on success. */
    public static native String nativeLoadMulti(String zhPath, String enPath,
                                                String vadPath, String paraPath, String lidPath);

    /** Detects spoken language among zh-Hans / en, or returns null. */
    public static native String nativeDetectLang(float[] pcm);

    /* ===== 实时语音输入（session） ===== */

    /** Returns null on success, or an error message. */
    public static native String nativeStart(String lang);

    /** Returns a JSON array of recognition events, or null. */
    public static native String nativePush(float[] pcm);

    /** Returns a JSON array of final events and closes the session. */
    public static native String nativeFinish();

    /* ===== 导入音频识别（file，full-context） ===== */

    /** Returns null on success, or an error message. */
    public static native String nativeFileStart(String lang);

    /** Feeds 16 kHz mono float PCM; returns a JSON array of finished pieces, or null. */
    public static native String nativeFilePush(float[] pcm);

    /** Finishes the file and returns all pieces as a JSON array of {"text","start","end"}. */
    public static native String nativeFileFinish();

    public static native void nativeFileCancel();

    public static native void nativeRelease();
}
