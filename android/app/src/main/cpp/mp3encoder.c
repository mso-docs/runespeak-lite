// JNI bridge to LAME for Mp3Encoder.kt: mono 16-bit PCM in, MP3 frames out.
#include <jni.h>
#include <stdlib.h>
#include <lame.h>

JNIEXPORT jlong JNICALL
Java_org_runespeak_lite_Mp3Encoder_nativeOpen(JNIEnv *env, jclass cls, jint rate, jint kbps) {
    lame_global_flags *flags = lame_init();
    if (!flags) return 0;
    lame_set_num_channels(flags, 1);
    lame_set_mode(flags, MONO);
    lame_set_in_samplerate(flags, rate);
    lame_set_out_samplerate(flags, rate);
    lame_set_brate(flags, kbps);
    lame_set_VBR(flags, vbr_off);
    lame_set_quality(flags, 2);
    lame_set_write_id3tag_automatic(flags, 0);
    if (lame_init_params(flags) < 0) { lame_close(flags); return 0; }
    return (jlong) (intptr_t) flags;
}

JNIEXPORT jint JNICALL
Java_org_runespeak_lite_Mp3Encoder_nativeEncode(JNIEnv *env, jclass cls, jlong handle, jshortArray pcm, jint count, jbyteArray out) {
    lame_global_flags *flags = (lame_global_flags *) (intptr_t) handle;
    jshort *samples = (*env)->GetShortArrayElements(env, pcm, NULL);
    jbyte *bytes = (*env)->GetByteArrayElements(env, out, NULL);
    int written = lame_encode_buffer(flags, samples, samples, count, (unsigned char *) bytes, (*env)->GetArrayLength(env, out));
    (*env)->ReleaseShortArrayElements(env, pcm, samples, JNI_ABORT);
    (*env)->ReleaseByteArrayElements(env, out, bytes, 0);
    return written;
}

JNIEXPORT jint JNICALL
Java_org_runespeak_lite_Mp3Encoder_nativeFlush(JNIEnv *env, jclass cls, jlong handle, jbyteArray out) {
    lame_global_flags *flags = (lame_global_flags *) (intptr_t) handle;
    jbyte *bytes = (*env)->GetByteArrayElements(env, out, NULL);
    int written = lame_encode_flush(flags, (unsigned char *) bytes, (*env)->GetArrayLength(env, out));
    (*env)->ReleaseByteArrayElements(env, out, bytes, 0);
    return written;
}

JNIEXPORT void JNICALL
Java_org_runespeak_lite_Mp3Encoder_nativeClose(JNIEnv *env, jclass cls, jlong handle) {
    if (handle) lame_close((lame_global_flags *) (intptr_t) handle);
}
