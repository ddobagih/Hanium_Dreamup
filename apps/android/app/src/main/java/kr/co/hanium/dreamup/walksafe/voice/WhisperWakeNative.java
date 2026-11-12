package kr.co.hanium.dreamup.walksafe.voice;
/** Native wake-only decoder. */
final class WhisperWakeNative {
    static { System.loadLibrary("wakeprobe"); }
    native boolean loadModel(String path);
    native boolean loadVad(String path);
    native int[] segments(short[] samples);
    native String transcribe(short[] samples);
    native void release();
}
