#include <jni.h>
#include <cstdint>
#include "opus.h"
#include "wind_dsp.h"

extern "C" {

JNIEXPORT jlong JNICALL
Java_com_ridecom_codec_OpusCodec_nativeCreateEncoder(
    JNIEnv*,
    jobject,
    jint sampleRate,
    jint channels,
    jint bitrateBps,
    jboolean isMusic
) {
    int err = OPUS_OK;
    const int app = isMusic ? OPUS_APPLICATION_AUDIO : OPUS_APPLICATION_VOIP;
    OpusEncoder* enc = opus_encoder_create(sampleRate, channels, app, &err);
    if (err != OPUS_OK || enc == nullptr) {
        return 0L;
    }
    if (isMusic) {
        opus_encoder_ctl(enc, OPUS_SET_BITRATE(44000));
        opus_encoder_ctl(enc, OPUS_SET_COMPLEXITY(8));
        opus_encoder_ctl(enc, OPUS_SET_SIGNAL(OPUS_SIGNAL_MUSIC));
        opus_encoder_ctl(enc, OPUS_SET_MAX_BANDWIDTH(OPUS_BANDWIDTH_WIDEBAND));
        opus_encoder_ctl(enc, OPUS_SET_VBR(1));
        opus_encoder_ctl(enc, OPUS_SET_INBAND_FEC(0));
        opus_encoder_ctl(enc, OPUS_SET_PACKET_LOSS_PERC(0));
    } else {
        opus_encoder_ctl(enc, OPUS_SET_BITRATE(bitrateBps));
        opus_encoder_ctl(enc, OPUS_SET_COMPLEXITY(5));
        opus_encoder_ctl(enc, OPUS_SET_SIGNAL(OPUS_SIGNAL_VOICE));
        opus_encoder_ctl(enc, OPUS_SET_INBAND_FEC(1));
        opus_encoder_ctl(enc, OPUS_SET_PACKET_LOSS_PERC(20));
    }
    opus_encoder_ctl(enc, OPUS_SET_DTX(0));
    return reinterpret_cast<jlong>(enc);
}

JNIEXPORT void JNICALL
Java_com_ridecom_codec_OpusCodec_nativeDestroyEncoder(
    JNIEnv*,
    jobject,
    jlong handle
) {
    if (handle != 0L) {
        opus_encoder_destroy(reinterpret_cast<OpusEncoder*>(handle));
    }
}

JNIEXPORT void JNICALL
Java_com_ridecom_codec_OpusCodec_nativeSetBitrate(
    JNIEnv*,
    jobject,
    jlong handle,
    jint bitrateBps
) {
    if (handle != 0L) {
        opus_encoder_ctl(reinterpret_cast<OpusEncoder*>(handle), OPUS_SET_BITRATE(bitrateBps));
    }
}

JNIEXPORT void JNICALL
Java_com_ridecom_codec_OpusCodec_nativeSetMusicMode(
    JNIEnv*,
    jobject,
    jlong handle,
    jboolean musicMode,
    jint voiceBitrateBps
) {
    if (handle != 0L) {
        auto* enc = reinterpret_cast<OpusEncoder*>(handle);
        if (musicMode) {
            opus_encoder_ctl(enc, OPUS_SET_SIGNAL(OPUS_SIGNAL_MUSIC));
            opus_encoder_ctl(enc, OPUS_SET_MAX_BANDWIDTH(OPUS_BANDWIDTH_WIDEBAND));
            opus_encoder_ctl(enc, OPUS_SET_BITRATE(44000));
            opus_encoder_ctl(enc, OPUS_SET_COMPLEXITY(8));
            opus_encoder_ctl(enc, OPUS_SET_VBR(1));
            opus_encoder_ctl(enc, OPUS_SET_INBAND_FEC(0));
            opus_encoder_ctl(enc, OPUS_SET_PACKET_LOSS_PERC(0));
        } else {
            opus_encoder_ctl(enc, OPUS_SET_SIGNAL(OPUS_SIGNAL_VOICE));
            opus_encoder_ctl(enc, OPUS_SET_BITRATE(voiceBitrateBps));
            opus_encoder_ctl(enc, OPUS_SET_COMPLEXITY(5));
            opus_encoder_ctl(enc, OPUS_SET_INBAND_FEC(1));
            opus_encoder_ctl(enc, OPUS_SET_PACKET_LOSS_PERC(20));
        }
    }
}

JNIEXPORT jint JNICALL
Java_com_ridecom_codec_OpusCodec_nativeEncode(
    JNIEnv* env,
    jobject,
    jlong handle,
    jshortArray pcmArray,
    jint frameSamples,
    jbyteArray outArray
) {
    if (handle == 0L || pcmArray == nullptr || outArray == nullptr) return -1;
    if (frameSamples <= 0 || env->GetArrayLength(pcmArray) < frameSamples) return -1;

    jshort* pcm = env->GetShortArrayElements(pcmArray, nullptr);
    if (pcm == nullptr) return -1;
    jbyte* out = env->GetByteArrayElements(outArray, nullptr);
    if (out == nullptr) {
        env->ReleaseShortArrayElements(pcmArray, pcm, JNI_ABORT);
        return -1;
    }
    jsize maxBytes = env->GetArrayLength(outArray);

    int encoded = opus_encode(
        reinterpret_cast<OpusEncoder*>(handle),
        reinterpret_cast<const opus_int16*>(pcm),
        frameSamples,
        reinterpret_cast<unsigned char*>(out),
        maxBytes
    );

    env->ReleaseShortArrayElements(pcmArray, pcm, JNI_ABORT);
    env->ReleaseByteArrayElements(outArray, out, 0);
    return encoded;
}

JNIEXPORT jlong JNICALL
Java_com_ridecom_codec_OpusCodec_nativeCreateDecoder(
    JNIEnv*,
    jobject,
    jint sampleRate,
    jint channels
) {
    int err = OPUS_OK;
    OpusDecoder* dec = opus_decoder_create(sampleRate, channels, &err);
    if (err != OPUS_OK || dec == nullptr) {
        return 0L;
    }
    return reinterpret_cast<jlong>(dec);
}

JNIEXPORT void JNICALL
Java_com_ridecom_codec_OpusCodec_nativeDestroyDecoder(
    JNIEnv*,
    jobject,
    jlong handle
) {
    if (handle != 0L) {
        opus_decoder_destroy(reinterpret_cast<OpusDecoder*>(handle));
    }
}

JNIEXPORT jint JNICALL
Java_com_ridecom_codec_OpusCodec_nativeDecode(
    JNIEnv* env,
    jobject,
    jlong handle,
    jbyteArray packetArray,
    jint packetLen,
    jshortArray outPcmArray,
    jint frameSamples,
    jboolean decodeFec
) {
    if (handle == 0L || outPcmArray == nullptr) return -1;
    if (frameSamples <= 0 || env->GetArrayLength(outPcmArray) < frameSamples) return -1;

    const bool hasPacket = (packetArray != nullptr && packetLen > 0 && packetLen <= env->GetArrayLength(packetArray));
    jbyte* packet = hasPacket ? env->GetByteArrayElements(packetArray, nullptr) : nullptr;
    jshort* outPcm = env->GetShortArrayElements(outPcmArray, nullptr);
    if (outPcm == nullptr) {
        if (packet != nullptr) {
            env->ReleaseByteArrayElements(packetArray, packet, JNI_ABORT);
        }
        return -1;
    }

    int decoded = opus_decode(
        reinterpret_cast<OpusDecoder*>(handle),
        reinterpret_cast<const unsigned char*>(packet),
        packet != nullptr ? packetLen : 0,
        reinterpret_cast<opus_int16*>(outPcm),
        frameSamples,
        decodeFec ? 1 : 0
    );

    if (packet != nullptr) {
        env->ReleaseByteArrayElements(packetArray, packet, JNI_ABORT);
    }
    env->ReleaseShortArrayElements(outPcmArray, outPcm, 0);
    return decoded;
}

// =========================================================================
// Motorcycle Wind-Noise Killer DSP JNI
// =========================================================================

JNIEXPORT jlong JNICALL
Java_com_ridecom_audio_WindDsp_nativeCreate(JNIEnv*, jobject, jint mode) {
    auto* dsp = new ridecom::MotorcycleWindDsp();
    dsp->setMode(static_cast<ridecom::WindMode>(mode));
    return reinterpret_cast<jlong>(dsp);
}

JNIEXPORT void JNICALL
Java_com_ridecom_audio_WindDsp_nativeDestroy(JNIEnv*, jobject, jlong handle) {
    if (handle != 0L) {
        delete reinterpret_cast<ridecom::MotorcycleWindDsp*>(handle);
    }
}

JNIEXPORT void JNICALL
Java_com_ridecom_audio_WindDsp_nativeSetMode(JNIEnv*, jobject, jlong handle, jint mode) {
    if (handle != 0L) {
        reinterpret_cast<ridecom::MotorcycleWindDsp*>(handle)
            ->setMode(static_cast<ridecom::WindMode>(mode));
    }
}

JNIEXPORT void JNICALL
Java_com_ridecom_audio_WindDsp_nativeProcess(
    JNIEnv* env,
    jobject,
    jlong handle,
    jshortArray pcmArray,
    jfloatArray statsOut
) {
    if (handle == 0L || pcmArray == nullptr) return;
    auto* dsp = reinterpret_cast<ridecom::MotorcycleWindDsp*>(handle);
    jsize len = env->GetArrayLength(pcmArray);
    if (len <= 0) return;
    jshort* pcm = env->GetShortArrayElements(pcmArray, nullptr);
    if (pcm == nullptr) return;

    dsp->processFrame(reinterpret_cast<int16_t*>(pcm), static_cast<int>(len));

    env->ReleaseShortArrayElements(pcmArray, pcm, 0);

    if (statsOut != nullptr && env->GetArrayLength(statsOut) >= 3) {
        jfloat stats[3] = {
            dsp->lastSpeechBandDb(),
            dsp->lastNoiseFloorDb(),
            dsp->lastSpeechConfidence()
        };
        env->SetFloatArrayRegion(statsOut, 0, 3, stats);
    } else if (statsOut != nullptr && env->GetArrayLength(statsOut) >= 2) {
        jfloat stats[2] = { dsp->lastSpeechBandDb(), dsp->lastNoiseFloorDb() };
        env->SetFloatArrayRegion(statsOut, 0, 2, stats);
    }
}

} // extern "C"
