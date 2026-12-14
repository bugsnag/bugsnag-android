#include <jni.h>
#include <stdlib.h>

#include <greatest/greatest.h>

#include "jni_cache.h"
#include "metadata.h"
#include "utils/string.h"

/*
 * Tests for bsg_apply_event_java_state, which JNI_NativeBridge_synchronizeState
 * uses to copy fetched Java state into the native event.
 *
 * On its final retry synchronizeState may hold state that is older than values
 * written since by the dedicated setters (updateIsLaunching, updateUserId, ...),
 * so it calls bsg_apply_event_java_state with apply_setter_owned = false. These
 * tests check that this fallback never overwrites a setter-owned field, while
 * still syncing the fields that have no setter.
 *
 * The Java state is built by NativeSyncStateFallbackTest.kt with values that
 * differ from the "current" values seeded below, so any field that the
 * fallback wrongly applies shows up as a mismatch.
 */

static JNIEnv *test_env;
static bsg_event_java_state test_state;

/** Seeds an event with the newer values that the setters would have written */
static bugsnag_event *create_current_event(void) {
  bugsnag_event *event = calloc(1, sizeof(bugsnag_event));
  bsg_strncpy(event->context, "CurrentContext", sizeof(event->context));
  bsg_strncpy(event->user.id, "current-user", sizeof(event->user.id));
  bsg_strncpy(event->user.name, "Current Name", sizeof(event->user.name));
  bsg_strncpy(event->user.email, "current@example.com",
              sizeof(event->user.email));

  bsg_strncpy(event->app.version, "2.0.0", sizeof(event->app.version));
  bsg_strncpy(event->app.build_uuid, "current-uuid",
              sizeof(event->app.build_uuid));
  bsg_strncpy(event->app.release_stage, "production",
              sizeof(event->app.release_stage));
  event->app.in_foreground = false;
  // updateInForeground(false) resets the foreground duration offset
  event->app.duration_in_foreground_ms_offset = 0;
  event->app.is_launching = false;

  bsg_strncpy(event->device.orientation, "landscape",
              sizeof(event->device.orientation));
  return event;
}

static enum greatest_test_res
assert_non_setter_fields_applied(bugsnag_event *event) {
  // app fields without a setter
  ASSERT_STR_EQ("arm64-v8a", event->app.binary_arch);
  ASSERT_STR_EQ("com.example.app", event->app.id);
  ASSERT_STR_EQ("android", event->app.type);
  ASSERT_EQ(42, event->app.version_code);

  // device fields without a setter
  ASSERT_STR_EQ("device-id", event->device.id);
  ASSERT(event->device.jailbroken);
  ASSERT_STR_EQ("Example", event->device.manufacturer);
  ASSERT_STR_EQ("Model X", event->device.model);
  ASSERT_STR_EQ("14", event->device.os_version);
  PASS();
}

TEST fallback_preserves_setter_owned_fields(void) {
  bugsnag_event *event = create_current_event();

  bsg_apply_event_java_state(test_env, event, &test_state, false);

  // setter-owned fields keep their newer values
  ASSERT_FALSE(event->app.is_launching);
  ASSERT_FALSE(event->app.in_foreground);
  ASSERT_EQ(0, event->app.duration_in_foreground_ms_offset);
  ASSERT_STR_EQ("2.0.0", event->app.version);
  ASSERT_STR_EQ("current-uuid", event->app.build_uuid);
  ASSERT_STR_EQ("production", event->app.release_stage);
  ASSERT_STR_EQ("landscape", event->device.orientation);
  ASSERT_STR_EQ("CurrentContext", event->context);
  ASSERT_STR_EQ("current-user", event->user.id);
  ASSERT_STR_EQ("Current Name", event->user.name);
  ASSERT_STR_EQ("current@example.com", event->user.email);

  // everything else is still synced
  CHECK_CALL(assert_non_setter_fields_applied(event));

  free(event);
  PASS();
}

TEST full_apply_overwrites_setter_owned_fields(void) {
  bugsnag_event *event = create_current_event();

  bsg_apply_event_java_state(test_env, event, &test_state, true);

  ASSERT(event->app.is_launching);
  ASSERT(event->app.in_foreground);
  ASSERT_EQ(500, event->app.duration_in_foreground_ms_offset);
  ASSERT_STR_EQ("1.0.0", event->app.version);
  ASSERT_STR_EQ("stale-uuid", event->app.build_uuid);
  ASSERT_STR_EQ("development", event->app.release_stage);
  ASSERT_STR_EQ("portrait", event->device.orientation);
  ASSERT_STR_EQ("StaleContext", event->context);
  ASSERT_STR_EQ("stale-user", event->user.id);
  ASSERT_STR_EQ("Stale Name", event->user.name);
  ASSERT_STR_EQ("stale@example.com", event->user.email);

  CHECK_CALL(assert_non_setter_fields_applied(event));

  free(event);
  PASS();
}

SUITE(suite_java_state) {
  RUN_TEST(fallback_preserves_setter_owned_fields);
  RUN_TEST(full_apply_overwrites_setter_owned_fields);
}

extern int run_test_suite(void (*test_suite)(void));

JNIEXPORT jint JNICALL
Java_com_bugsnag_android_ndk_NativeSyncStateFallbackTest_run(
    JNIEnv *env, jobject thiz, jstring context, jobject app, jobject device,
    jobject user) {
  if (!bsg_jni_cache_init(env)) {
    return -1;
  }

  test_env = env;
  test_state.context = context;
  test_state.app = app;
  test_state.device = device;
  test_state.user = user;
  test_state.fetched = true;

  int result = run_test_suite(suite_java_state);

  // the references belong to the Java caller: don't release them here
  test_state.fetched = false;
  test_env = NULL;
  return result;
}
