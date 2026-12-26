#include <jni.h>
#include <android/asset_manager_jni.h>
#include <string>
#include <vector>
#include "whisper.h"

extern "C" JNIEXPORT jlong JNICALL
Java_io_exempale_xmp_VoiceEngine_open(JNIEnv *env, jobject, jobject assets) {
    auto manager = AAssetManager_fromJava(env, assets);
    if (!manager) return 0;
    auto asset = AAssetManager_open(manager, "whisper.bin", AASSET_MODE_BUFFER);
    if (!asset) return 0;
    auto params = whisper_context_default_params();
    params.use_gpu = false;
    const void *data = AAsset_getBuffer(asset);
    auto ctx = data ? whisper_init_from_buffer_with_params(
        const_cast<void *>(data), AAsset_getLength(asset), params) : nullptr;
    AAsset_close(asset);
    return reinterpret_cast<jlong>(ctx);
}

extern "C" JNIEXPORT jbyteArray JNICALL
Java_io_exempale_xmp_VoiceEngine_decode(JNIEnv *env, jobject, jlong handle, jfloatArray input) {
    auto ctx = reinterpret_cast<whisper_context *>(handle);
    std::vector<float> pcm(env->GetArrayLength(input));
    env->GetFloatArrayRegion(input, 0, pcm.size(), pcm.data());
    auto p = whisper_full_default_params(WHISPER_SAMPLING_GREEDY);
    p.n_threads = 2;
    p.language = "auto";
    p.no_context = true;
    p.translate = false;
    p.print_progress = p.print_realtime = p.print_special = p.print_timestamps = false;
    p.suppress_nst = true;
    p.temperature_inc = 0;
    p.greedy.best_of = 1;
    if (whisper_full(ctx, p, pcm.data(), pcm.size()) != 0) return nullptr;
    std::string text;
    for (int i = 0; i < whisper_full_n_segments(ctx); ++i) {
        if (whisper_full_get_segment_no_speech_prob(ctx, i) > .65f) continue;
        if (!text.empty()) text += "\n";
        text += whisper_full_get_segment_text(ctx, i);
    }
    auto bytes = env->NewByteArray(text.size());
    if (bytes) env->SetByteArrayRegion(bytes, 0, text.size(), reinterpret_cast<const jbyte *>(text.data()));
    return bytes;
}

extern "C" JNIEXPORT void JNICALL
Java_io_exempale_xmp_VoiceEngine_close(JNIEnv *, jobject, jlong handle) {
    whisper_free(reinterpret_cast<whisper_context *>(handle));
}
