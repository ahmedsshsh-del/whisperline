#include "voice_engine.h"

#include <android/log.h>
#include <jni.h>
#include <string>
#include <vector>

namespace {

constexpr const char* kTag = "WhisperLine-JNI";
JavaVM* gJavaVm = nullptr;

struct JniEngineContext {
    whisperline::VoiceEngine engine;
    jobject kotlinCallbackObj{nullptr};
    jmethodID onRelaySendMethod{nullptr};
    jmethodID onSignalingPacketMethod{nullptr};
};

JNIEnv* attachCurrentThread(bool* didAttach) {
    *didAttach = false;
    if (gJavaVm == nullptr) return nullptr;
    JNIEnv* env = nullptr;
    const jint status = gJavaVm->GetEnv(reinterpret_cast<void**>(&env), JNI_VERSION_1_6);
    if (status == JNI_OK) {
        return env;
    }
    if (status == JNI_EDETACHED) {
        if (gJavaVm->AttachCurrentThread(&env, nullptr) == JNI_OK) {
            *didAttach = true;
            return env;
        }
    }
    return nullptr;
}

void detachIfNeeded(bool didAttach) {
    if (didAttach && gJavaVm != nullptr) {
        gJavaVm->DetachCurrentThread();
    }
}

std::vector<uint8_t> jbyteArrayToVector(JNIEnv* env, jbyteArray arr) {
    std::vector<uint8_t> out;
    if (arr == nullptr) return out;
    const jsize len = env->GetArrayLength(arr);
    if (len <= 0) return out;
    out.resize(static_cast<size_t>(len));
    env->GetByteArrayRegion(arr, 0, len, reinterpret_cast<jbyte*>(out.data()));
    return out;
}

std::string jstringToString(JNIEnv* env, jstring str) {
    if (str == nullptr) return {};
    const char* chars = env->GetStringUTFChars(str, nullptr);
    if (chars == nullptr) return {};
    std::string out(chars);
    env->ReleaseStringUTFChars(str, chars);
    return out;
}

} // namespace

extern "C" {

JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM* vm, void* /*reserved*/) {
    gJavaVm = vm;
    return JNI_VERSION_1_6;
}

JNIEXPORT jlong JNICALL
Java_com_whisperline_app_audio_NativeVoiceEngine_nativeCreate(
    JNIEnv* env,
    jobject thiz
) {
    auto* ctx = new JniEngineContext();
    ctx->kotlinCallbackObj = env->NewGlobalRef(thiz);
    jclass cls = env->GetObjectClass(thiz);
    ctx->onRelaySendMethod = env->GetMethodID(cls, "onNativeRelaySend", "([B)V");
    ctx->onSignalingPacketMethod = env->GetMethodID(cls, "onNativeSignalingPacket", "([BLjava/lang/String;I)V");
    env->DeleteLocalRef(cls);

    ctx->engine.setTransportCallbacks(
        [ctx](const uint8_t* packet, size_t len) {
            if (ctx->kotlinCallbackObj == nullptr || ctx->onRelaySendMethod == nullptr) return;
            bool attached = false;
            JNIEnv* cbEnv = attachCurrentThread(&attached);
            if (cbEnv == nullptr) return;
            jbyteArray arr = cbEnv->NewByteArray(static_cast<jsize>(len));
            if (arr != nullptr) {
                cbEnv->SetByteArrayRegion(arr, 0, static_cast<jsize>(len), reinterpret_cast<const jbyte*>(packet));
                cbEnv->CallVoidMethod(ctx->kotlinCallbackObj, ctx->onRelaySendMethod, arr);
                cbEnv->DeleteLocalRef(arr);
            }
            if (cbEnv->ExceptionCheck()) {
                cbEnv->ExceptionClear();
            }
            detachIfNeeded(attached);
        },
        [ctx](const uint8_t* data, size_t len, const char* senderIp, int senderPort) {
            if (ctx->kotlinCallbackObj == nullptr || ctx->onSignalingPacketMethod == nullptr) return;
            bool attached = false;
            JNIEnv* cbEnv = attachCurrentThread(&attached);
            if (cbEnv == nullptr) return;
            jbyteArray arr = cbEnv->NewByteArray(static_cast<jsize>(len));
            jstring ipStr = cbEnv->NewStringUTF(senderIp != nullptr ? senderIp : "");
            if (arr != nullptr && ipStr != nullptr) {
                cbEnv->SetByteArrayRegion(arr, 0, static_cast<jsize>(len), reinterpret_cast<const jbyte*>(data));
                cbEnv->CallVoidMethod(ctx->kotlinCallbackObj, ctx->onSignalingPacketMethod, arr, ipStr, static_cast<jint>(senderPort));
            }
            if (arr != nullptr) cbEnv->DeleteLocalRef(arr);
            if (ipStr != nullptr) cbEnv->DeleteLocalRef(ipStr);
            if (cbEnv->ExceptionCheck()) {
                cbEnv->ExceptionClear();
            }
            detachIfNeeded(attached);
        }
    );

    return reinterpret_cast<jlong>(ctx);
}

JNIEXPORT void JNICALL
Java_com_whisperline_app_audio_NativeVoiceEngine_nativeDestroy(
    JNIEnv* env,
    jobject /*thiz*/,
    jlong handle
) {
    auto* ctx = reinterpret_cast<JniEngineContext*>(handle);
    if (ctx == nullptr) return;
    ctx->engine.stopCall();
    if (ctx->kotlinCallbackObj != nullptr) {
        env->DeleteGlobalRef(ctx->kotlinCallbackObj);
        ctx->kotlinCallbackObj = nullptr;
    }
    delete ctx;
}

JNIEXPORT jboolean JNICALL
Java_com_whisperline_app_audio_NativeVoiceEngine_nativeStartCall(
    JNIEnv* env,
    jobject /*thiz*/,
    jlong handle,
    jstring remoteIp,
    jint remotePort,
    jint localPort,
    jbyteArray txKey,
    jbyteArray rxKey,
    jbyteArray sessionId,
    jint adoptedUdpFd,
    jbyteArray udpRelayPrefix,
    jboolean useWebSocketRelay
) {
    auto* ctx = reinterpret_cast<JniEngineContext*>(handle);
    if (ctx == nullptr) return JNI_FALSE;

    whisperline::TransportConfig cfg;
    cfg.remoteIp = jstringToString(env, remoteIp);
    cfg.remotePort = static_cast<int>(remotePort);
    cfg.localPort = static_cast<int>(localPort);
    cfg.txKey = jbyteArrayToVector(env, txKey);
    cfg.rxKey = jbyteArrayToVector(env, rxKey);
    cfg.sessionId = jbyteArrayToVector(env, sessionId);
    cfg.adoptedUdpFd = static_cast<int>(adoptedUdpFd);
    cfg.udpRelayPrefix = jbyteArrayToVector(env, udpRelayPrefix);
    cfg.useWebSocketRelay = (useWebSocketRelay == JNI_TRUE);

    const bool ok = ctx->engine.startCall(cfg);
    return ok ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT void JNICALL
Java_com_whisperline_app_audio_NativeVoiceEngine_nativeUpdateRemoteEndpoint(
    JNIEnv* env,
    jobject /*thiz*/,
    jlong handle,
    jstring remoteIp,
    jint remotePort,
    jbyteArray udpRelayPrefix,
    jboolean useWebSocketRelay,
    jint adoptedUdpFd
) {
    auto* ctx = reinterpret_cast<JniEngineContext*>(handle);
    if (ctx == nullptr) return;
    ctx->engine.updateRemoteEndpoint(
        jstringToString(env, remoteIp),
        static_cast<int>(remotePort),
        jbyteArrayToVector(env, udpRelayPrefix),
        useWebSocketRelay == JNI_TRUE,
        static_cast<int>(adoptedUdpFd)
    );
}

JNIEXPORT void JNICALL
Java_com_whisperline_app_audio_NativeVoiceEngine_nativeSetMuted(
    JNIEnv* /*env*/,
    jobject /*thiz*/,
    jlong handle,
    jboolean muted
) {
    auto* ctx = reinterpret_cast<JniEngineContext*>(handle);
    if (ctx == nullptr) return;
    ctx->engine.setMuted(muted == JNI_TRUE);
}

JNIEXPORT void JNICALL
Java_com_whisperline_app_audio_NativeVoiceEngine_nativeSetNoiseSuppressionEnabled(
    JNIEnv* /*env*/,
    jobject /*thiz*/,
    jlong handle,
    jboolean enabled
) {
    auto* ctx = reinterpret_cast<JniEngineContext*>(handle);
    if (ctx == nullptr) return;
    ctx->engine.setNoiseSuppressionEnabled(enabled == JNI_TRUE);
}

JNIEXPORT void JNICALL
Java_com_whisperline_app_audio_NativeVoiceEngine_nativeOnRelayPacketReceived(
    JNIEnv* env,
    jobject /*thiz*/,
    jlong handle,
    jbyteArray packet
) {
    auto* ctx = reinterpret_cast<JniEngineContext*>(handle);
    if (ctx == nullptr || packet == nullptr) return;
    const jsize len = env->GetArrayLength(packet);
    if (len <= 0) return;
    jbyte* bytes = env->GetByteArrayElements(packet, nullptr);
    if (bytes != nullptr) {
        ctx->engine.onRelayPacketReceived(reinterpret_cast<const uint8_t*>(bytes), static_cast<size_t>(len));
        env->ReleaseByteArrayElements(packet, bytes, JNI_ABORT);
    }
}

JNIEXPORT jlongArray JNICALL
Java_com_whisperline_app_audio_NativeVoiceEngine_nativeGetCallStats(
    JNIEnv* env,
    jobject /*thiz*/,
    jlong handle
) {
    jlongArray out = env->NewLongArray(12);
    if (out == nullptr) return nullptr;

    jlong vals[12] = {0};
    auto* ctx = reinterpret_cast<JniEngineContext*>(handle);
    if (ctx != nullptr) {
        const auto s = ctx->engine.getCallStats();
        vals[0] = static_cast<jlong>(s.rttMs);
        vals[1] = static_cast<jlong>(s.jitterMs * 100.0f);       // hundredths of ms
        vals[2] = static_cast<jlong>(s.packetLossPct * 100.0f);  // hundredths of %
        vals[3] = static_cast<jlong>(s.bitrateKbps);
        vals[4] = static_cast<jlong>(s.jitterDelayMs);
        vals[5] = static_cast<jlong>(s.packetsSent);
        vals[6] = static_cast<jlong>(s.packetsReceived);
        vals[7] = static_cast<jlong>(s.bytesSent);
        vals[8] = static_cast<jlong>(s.bytesReceived);
        vals[9] = s.lowLatencyAudio ? 1L : 0L;
        vals[10] = s.noiseSuppressionEnabled ? 1L : 0L;
        vals[11] = s.usingRelay ? 1L : 0L;
    }
    env->SetLongArrayRegion(out, 0, 12, vals);
    return out;
}

JNIEXPORT void JNICALL
Java_com_whisperline_app_audio_NativeVoiceEngine_nativeStopCall(
    JNIEnv* /*env*/,
    jobject /*thiz*/,
    jlong handle
) {
    auto* ctx = reinterpret_cast<JniEngineContext*>(handle);
    if (ctx == nullptr) return;
    ctx->engine.stopCall();
}

} // extern "C"
