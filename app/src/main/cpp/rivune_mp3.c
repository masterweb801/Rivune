/* JNI wrapper around LAME for Mp3Encoder.java. One handle encodes one song. */
#include <jni.h>
#include <stdint.h>
#include <stddef.h>
#include "lame.h"

static lame_global_flags *handle_of(jlong handle) {
    return (lame_global_flags *)(intptr_t)handle;
}

JNIEXPORT jlong JNICALL
Java_com_logicrealm_rivune_Mp3Encoder_nOpen(JNIEnv *env, jclass cls, jint channels, jint sampleRate, jint bitrate, jint quality) {
    (void)env; (void)cls;
    lame_global_flags *gfp = lame_init();
    if (!gfp) return 0;
    lame_set_errorf(gfp, NULL);
    lame_set_debugf(gfp, NULL);
    lame_set_msgf(gfp, NULL);
    lame_set_num_channels(gfp, channels);
    lame_set_in_samplerate(gfp, sampleRate);
    /* Keep the input rate. Without this LAME can pick a lower output rate at low bitrates,
       and the stream then plays nearly silent. */
    lame_set_out_samplerate(gfp, sampleRate);
    lame_set_brate(gfp, bitrate);
    lame_set_mode(gfp, channels == 2 ? JOINT_STEREO : MONO);
    lame_set_quality(gfp, quality);
    lame_set_write_id3tag_automatic(gfp, 0);
    if (lame_init_params(gfp) < 0) {
        lame_close(gfp);
        return 0;
    }
    return (jlong)(intptr_t)gfp;
}

JNIEXPORT jint JNICALL
Java_com_logicrealm_rivune_Mp3Encoder_nEncode(JNIEnv *env, jclass cls, jlong handle, jshortArray left, jshortArray right, jint count, jbyteArray out) {
    (void)cls;
    lame_global_flags *gfp = handle_of(handle);
    if (!gfp || !left || !out) return -1;
    jshort *l = (*env)->GetShortArrayElements(env, left, NULL);
    jshort *r = right ? (*env)->GetShortArrayElements(env, right, NULL) : NULL;
    jbyte *o = (*env)->GetByteArrayElements(env, out, NULL);
    jsize outLength = (*env)->GetArrayLength(env, out);
    int written = lame_encode_buffer(gfp, l, r ? r : l, (int)count, (unsigned char *)o, (int)outLength);
    (*env)->ReleaseByteArrayElements(env, out, o, 0);
    if (r) (*env)->ReleaseShortArrayElements(env, right, r, JNI_ABORT);
    (*env)->ReleaseShortArrayElements(env, left, l, JNI_ABORT);
    return (jint)written;
}

JNIEXPORT jint JNICALL
Java_com_logicrealm_rivune_Mp3Encoder_nFlush(JNIEnv *env, jclass cls, jlong handle, jbyteArray out) {
    (void)cls;
    lame_global_flags *gfp = handle_of(handle);
    if (!gfp || !out) return -1;
    jbyte *o = (*env)->GetByteArrayElements(env, out, NULL);
    jsize outLength = (*env)->GetArrayLength(env, out);
    int written = lame_encode_flush(gfp, (unsigned char *)o, (int)outLength);
    (*env)->ReleaseByteArrayElements(env, out, o, 0);
    return (jint)written;
}

JNIEXPORT void JNICALL
Java_com_logicrealm_rivune_Mp3Encoder_nClose(JNIEnv *env, jclass cls, jlong handle) {
    (void)env; (void)cls;
    lame_global_flags *gfp = handle_of(handle);
    if (gfp) lame_close(gfp);
}
