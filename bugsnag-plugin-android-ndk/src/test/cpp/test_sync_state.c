#include <jni.h>

#include "bugsnag_ndk.h"

/*
 * JNI glue for NativeSyncStateRetryTest.kt, which tests the fetch/apply retry
 * loop of NativeBridge.synchronizeState (bsg_synchronize_java_state).
 *
 * The real fetch calls NativeInterface. Here the fetch calls back into the
 * Kotlin test instead, so the test can run real NativeBridge setters while the
 * fetch is in progress, which is the race the retry loop exists to handle.
 */

static jobject test_instance;
static jmethodID on_fetch_method;
static int fetch_count;

static void fake_fetch(JNIEnv *env, bsg_event_java_state *state) {
  fetch_count++;
  state->context = NULL;
  state->device = NULL;
  state->user = NULL;
  // returns the app map as it was read before any setter ran during this fetch
  state->app = (*env)->CallObjectMethod(env, test_instance, on_fetch_method,
                                        (jint)fetch_count);
  state->fetched = true;
}

/**
 * Runs bsg_synchronize_java_state with the fake fetch.
 *
 * @return [result, attempts made, fetches made]
 */
JNIEXPORT jintArray JNICALL
Java_com_bugsnag_android_ndk_NativeSyncStateRetryTest_synchronize(
    JNIEnv *env, jobject thiz) {
  jclass clz = (*env)->GetObjectClass(env, thiz);
  on_fetch_method =
      (*env)->GetMethodID(env, clz, "onFetch", "(I)Ljava/util/HashMap;");
  (*env)->DeleteLocalRef(env, clz);
  if (on_fetch_method == NULL) {
    return NULL;
  }

  test_instance = thiz;
  fetch_count = 0;
  int attempts = 0;
  bsg_sync_state_result result =
      bsg_synchronize_java_state(env, fake_fetch, &attempts);
  test_instance = NULL;

  jint values[] = {(jint)result, (jint)attempts, (jint)fetch_count};
  jintArray array = (*env)->NewIntArray(env, 3);
  if (array != NULL) {
    (*env)->SetIntArrayRegion(env, array, 0, 3, values);
  }
  return array;
}

JNIEXPORT jboolean JNICALL
Java_com_bugsnag_android_ndk_NativeSyncStateRetryTest_nextEventIsLaunching(
    JNIEnv *env, jobject thiz) {
  return (jboolean)bsg_next_event_is_launching();
}
