#include <jni.h>
#include <android/log.h>
#include <string>
#include <vector>
#include <chrono>
#include "whisper.h"
static whisper_context *ctx = nullptr;
extern "C" JNIEXPORT jboolean JNICALL Java_kr_co_hanium_dreamup_walksafe_voice_WhisperWakeNative_loadModel(JNIEnv* env, jobject, jstring path) {
 const char* p=env->GetStringUTFChars(path,nullptr);
 whisper_context_params cp=whisper_context_default_params(); cp.use_gpu=false;
 ctx=whisper_init_from_file_with_params(p,cp); env->ReleaseStringUTFChars(path,p); return ctx!=nullptr;
}
extern "C" JNIEXPORT jstring JNICALL Java_kr_co_hanium_dreamup_walksafe_voice_WhisperWakeNative_transcribe(JNIEnv* env, jobject, jshortArray pcm) {
 if(!ctx)return env->NewStringUTF("MODEL_NOT_LOADED");
 int n=env->GetArrayLength(pcm); std::vector<jshort> in(n);env->GetShortArrayRegion(pcm,0,n,in.data());std::vector<float> audio(n);
 for(int i=0;i<n;i++)audio[i]=in[i]/32768.0f;
 auto p=whisper_full_default_params(WHISPER_SAMPLING_BEAM_SEARCH);p.n_threads=4;p.language="ko";p.print_realtime=false;p.print_progress=false;p.print_timestamps=false;p.print_special=false;p.no_context=true;p.no_timestamps=true;p.beam_search.beam_size=5;p.audio_ctx=256;
 if(whisper_full(ctx,p,audio.data(),n)!=0)return env->NewStringUTF("INFERENCE_FAILED");std::string result;for(int i=0;i<whisper_full_n_segments(ctx);i++) result+=whisper_full_get_segment_text(ctx,i);
 return env->NewStringUTF(result.c_str());
}
static whisper_vad_context *vad = nullptr;
extern "C" JNIEXPORT jboolean JNICALL Java_kr_co_hanium_dreamup_walksafe_voice_WhisperWakeNative_loadVad(JNIEnv* env,jobject,jstring path) {
 const char *p=env->GetStringUTFChars(path,nullptr);auto c=whisper_vad_default_context_params();c.use_gpu=false;c.n_threads=1;vad=whisper_vad_init_from_file_with_params(p,c);env->ReleaseStringUTFChars(path,p);return vad!=nullptr;
}
extern "C" JNIEXPORT jintArray JNICALL Java_kr_co_hanium_dreamup_walksafe_voice_WhisperWakeNative_segments(JNIEnv *env,jobject,jshortArray pcm) {
 if(!vad)return nullptr;int n=env->GetArrayLength(pcm);std::vector<jshort> a(n);env->GetShortArrayRegion(pcm,0,n,a.data());std::vector<float>b(n);for(int i=0;i<n;i++)b[i]=a[i]/32768.0f;
 auto p=whisper_vad_default_params();p.min_silence_duration_ms=200;p.min_speech_duration_ms=250;p.speech_pad_ms=200;auto *s=whisper_vad_segments_from_samples(vad,p,b.data(),n);if(!s)return nullptr;int count=whisper_vad_segments_n_segments(s);std::vector<jint> z(count*2);for(int i=0;i<count;i++){z[2*i]=(int)(whisper_vad_segments_get_segment_t0(s,i)*160);z[2*i+1]=(int)(whisper_vad_segments_get_segment_t1(s,i)*160);}whisper_vad_free_segments(s);jintArray out=env->NewIntArray(z.size());if(!z.empty())env->SetIntArrayRegion(out,0,z.size(),z.data());return out;
}
extern "C" JNIEXPORT void JNICALL Java_kr_co_hanium_dreamup_walksafe_voice_WhisperWakeNative_release(JNIEnv*,jobject){if(vad){whisper_vad_free(vad);vad=nullptr;}if(ctx){whisper_free(ctx);ctx=nullptr;}}
