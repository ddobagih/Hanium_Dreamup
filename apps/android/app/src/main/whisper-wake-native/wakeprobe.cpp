#include <jni.h>
#include <string>
#include <vector>
#include <mutex>
#include <memory>
#include <new>
#include <cstdint>
#include "whisper.h"

// The public upstream text API is a C string. The pinned source extension below
// exposes its actual std::string length, including any embedded U+0000 bytes.
extern "C" size_t whisper_full_get_segment_text_length(whisper_context *, int);
namespace {
std::mutex native_mutex;
whisper_context *ctx = nullptr;
whisper_vad_context *vad = nullptr;
constexpr size_t max_transcript_bytes = 65536;
constexpr jsize max_pcm_samples = 128000;

void fail(JNIEnv *env, const char *category, const char *type = "java/lang/IllegalStateException") {
    if (env->ExceptionCheck()) return;
    jclass cls = env->FindClass(type);
    if (!cls || env->ExceptionCheck()) return;
    // Only fixed ASCII categories reach ThrowNew; never engine text/what().
    env->ThrowNew(cls, category);
    env->DeleteLocalRef(cls);
}
template<class T, class F> T guarded(JNIEnv *env, T fallback, F operation) noexcept {
    if (env->ExceptionCheck()) return fallback;
    try { return operation(); }
    catch (const std::bad_alloc &) { fail(env, "NATIVE_ALLOCATION_FAILED", "java/lang/OutOfMemoryError"); }
    catch (...) { fail(env, "NATIVE_OPERATION_FAILED"); }
    return fallback;
}
struct UtfPath {
    JNIEnv *env;
    jstring source;
    const char *bytes;
    UtfPath(JNIEnv *e, jstring s) : env(e), source(s), bytes(nullptr) {
        if (!s) { fail(env, "MODEL_PATH_NULL"); return; }
        bytes = env->GetStringUTFChars(s, nullptr);
    }
    ~UtfPath() { if (bytes) env->ReleaseStringUTFChars(source, bytes); }
};
bool samples(JNIEnv *env, jshortArray pcm, std::vector<float> &audio) {
    if (!pcm) { fail(env, "PCM_NULL"); return false; }
    const jsize n = env->GetArrayLength(pcm);
    if (env->ExceptionCheck()) return false;
    if (n <= 0 || n > max_pcm_samples) { fail(env, "PCM_LENGTH_INVALID"); return false; }
    std::vector<jshort> input(static_cast<size_t>(n));
    env->GetShortArrayRegion(pcm, 0, n, input.data());
    if (env->ExceptionCheck()) return false;
    audio.resize(static_cast<size_t>(n));
    for (jsize i=0; i<n; ++i) audio[i] = input[i] / 32768.0f;
    return true;
}
// Strict ordinary UTF-8, not JNI Modified UTF-8. Reject the entire transcript,
// never repair malformed bytes into a potentially accepted wake phrase.
jstring transcript(JNIEnv *env, const std::string &bytes) {
    if (bytes.size() > max_transcript_bytes) { fail(env, "TRANSCRIPT_TOO_LARGE"); return nullptr; }
    std::vector<jchar> units;
    units.reserve(bytes.size()); // UTF-16 code-unit count never exceeds UTF-8 bytes.
    for (size_t i=0; i<bytes.size();) {
        uint32_t cp = static_cast<unsigned char>(bytes[i++]);
        unsigned extra = 0;
        uint32_t minimum = 0;
        if (cp <= 0x7f) {}
        else if (cp >= 0xc2 && cp <= 0xdf) { cp &= 0x1f; extra=1; minimum=0x80; }
        else if (cp >= 0xe0 && cp <= 0xef) { cp &= 0x0f; extra=2; minimum=0x800; }
        else if (cp >= 0xf0 && cp <= 0xf4) { cp &= 0x07; extra=3; minimum=0x10000; }
        else { fail(env, "TRANSCRIPT_INVALID_UTF8"); return nullptr; }
        if (extra > bytes.size()-i) { fail(env, "TRANSCRIPT_INVALID_UTF8"); return nullptr; }
        for (unsigned j=0; j<extra; ++j) {
            const auto c = static_cast<unsigned char>(bytes[i++]);
            if ((c & 0xc0) != 0x80) { fail(env, "TRANSCRIPT_INVALID_UTF8"); return nullptr; }
            cp = (cp << 6) | (c & 0x3f);
        }
        if (cp < minimum || cp > 0x10ffff || (cp >= 0xd800 && cp <= 0xdfff)) {
            fail(env, "TRANSCRIPT_INVALID_UTF8"); return nullptr;
        }
        const size_t emitted = cp > 0xffff ? 2 : 1;
        if (units.size() > max_transcript_bytes-emitted) { fail(env, "TRANSCRIPT_TOO_LARGE"); return nullptr; }
        if (cp <= 0xffff) units.push_back(static_cast<jchar>(cp));
        else { cp -= 0x10000; units.push_back(static_cast<jchar>(0xd800+(cp>>10))); units.push_back(static_cast<jchar>(0xdc00+(cp&0x3ff))); }
    }
    static const jchar empty = 0;
    if (env->ExceptionCheck()) return nullptr;
    return env->NewString(units.empty() ? &empty : units.data(), static_cast<jsize>(units.size()));
}
}
extern "C" JNIEXPORT jboolean JNICALL Java_kr_co_hanium_dreamup_walksafe_voice_WhisperWakeNative_loadModel(JNIEnv *env, jobject, jstring path) {
    return guarded<jboolean>(env, JNI_FALSE, [&]() -> jboolean {
        std::lock_guard<std::mutex> lock(native_mutex);
        UtfPath p(env,path); if (!p.bytes || env->ExceptionCheck()) return JNI_FALSE;
        auto cp=whisper_context_default_params(); cp.use_gpu=false;
        auto *next=whisper_init_from_file_with_params(p.bytes,cp);
        if (!next) return JNI_FALSE;
        if (ctx) whisper_free(ctx);
        ctx=next; return JNI_TRUE;
    });
}
extern "C" JNIEXPORT jstring JNICALL Java_kr_co_hanium_dreamup_walksafe_voice_WhisperWakeNative_transcribe(JNIEnv *env, jobject, jshortArray pcm) {
    return guarded<jstring>(env, nullptr, [&]() -> jstring {
        std::lock_guard<std::mutex> lock(native_mutex);
        if (!ctx) { fail(env,"MODEL_NOT_LOADED"); return nullptr; }
        std::vector<float> audio; if (!samples(env,pcm,audio)) return nullptr;
        auto p=whisper_full_default_params(WHISPER_SAMPLING_BEAM_SEARCH);
        p.n_threads=4; p.language="ko"; p.print_realtime=false; p.print_progress=false;
        p.print_timestamps=false; p.print_special=false; p.no_context=true;
        p.no_timestamps=true; p.beam_search.beam_size=5; p.audio_ctx=256;
        if (whisper_full(ctx,p,audio.data(),static_cast<int>(audio.size())) != 0) { fail(env,"INFERENCE_FAILED"); return nullptr; }
        const int count=whisper_full_n_segments(ctx);
        if (count < 0 || static_cast<size_t>(count) > max_transcript_bytes) { fail(env,"TRANSCRIPT_TOO_LARGE"); return nullptr; }
        std::string result;
        for (int i=0; i<count; ++i) {
            const char *part=whisper_full_get_segment_text(ctx,i);
            if (!part) { fail(env,"TRANSCRIPT_NULL_SEGMENT"); return nullptr; }
            const size_t length=whisper_full_get_segment_text_length(ctx,i);
            if (length > max_transcript_bytes-result.size()) { fail(env,"TRANSCRIPT_TOO_LARGE"); return nullptr; }
            result.append(part,length);
        }
        // Copy all pieces under the same context lock, then decode once. UTF-8
        // sequences may legally cross token/segment boundaries.
        return transcript(env,result);
    });
}
extern "C" JNIEXPORT jboolean JNICALL Java_kr_co_hanium_dreamup_walksafe_voice_WhisperWakeNative_loadVad(JNIEnv *env,jobject,jstring path) {
    return guarded<jboolean>(env,JNI_FALSE,[&]() -> jboolean {
        std::lock_guard<std::mutex> lock(native_mutex);
        UtfPath p(env,path); if (!p.bytes || env->ExceptionCheck()) return JNI_FALSE;
        auto c=whisper_vad_default_context_params(); c.use_gpu=false; c.n_threads=1;
        auto *next=whisper_vad_init_from_file_with_params(p.bytes,c);
        if (!next) return JNI_FALSE;
        if (vad) whisper_vad_free(vad);
        vad=next; return JNI_TRUE;
    });
}
extern "C" JNIEXPORT jintArray JNICALL Java_kr_co_hanium_dreamup_walksafe_voice_WhisperWakeNative_segments(JNIEnv *env,jobject,jshortArray pcm) {
    return guarded<jintArray>(env,nullptr,[&]() -> jintArray {
        std::lock_guard<std::mutex> lock(native_mutex);
        if (!vad) return nullptr;
        std::vector<float> audio; if (!samples(env,pcm,audio)) return nullptr;
        auto p=whisper_vad_default_params(); p.min_silence_duration_ms=200; p.min_speech_duration_ms=250; p.speech_pad_ms=200;
        std::unique_ptr<whisper_vad_segments, decltype(&whisper_vad_free_segments)> s(whisper_vad_segments_from_samples(vad,p,audio.data(),static_cast<int>(audio.size())),whisper_vad_free_segments);
        if (!s) return nullptr;
        int count=whisper_vad_segments_n_segments(s.get());
        if (count < 0 || count > max_pcm_samples) { fail(env,"VAD_SEGMENT_COUNT_INVALID"); return nullptr; }
        std::vector<jint> ranges(static_cast<size_t>(count)*2);
        for (int i=0; i<count; ++i) {
            ranges[2*i]=static_cast<int>(whisper_vad_segments_get_segment_t0(s.get(),i)*160);
            ranges[2*i+1]=static_cast<int>(whisper_vad_segments_get_segment_t1(s.get(),i)*160);
        }
        auto out=env->NewIntArray(static_cast<jsize>(ranges.size()));
        if (!out || env->ExceptionCheck()) return nullptr;
        if (!ranges.empty()) env->SetIntArrayRegion(out,0,static_cast<jsize>(ranges.size()),ranges.data());
        if (env->ExceptionCheck()) return nullptr;
        return out;
    });
}
extern "C" JNIEXPORT void JNICALL Java_kr_co_hanium_dreamup_walksafe_voice_WhisperWakeNative_release(JNIEnv *env,jobject) {
    guarded<bool>(env,false,[&]() {
        std::lock_guard<std::mutex> lock(native_mutex);
        if (vad) { whisper_vad_free(vad); vad=nullptr; }
        if (ctx) { whisper_free(ctx); ctx=nullptr; }
        return true;
    });
}
