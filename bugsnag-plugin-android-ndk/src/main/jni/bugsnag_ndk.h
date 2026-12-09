/**
 * JNI interface between bugsnag-android-ndk Java and C++
 */
#ifndef BUGSNAG_NDK_H
#define BUGSNAG_NDK_H

#include <stdatomic.h>
#include <stdbool.h>

#include "event.h"
#include "include/bugsnag.h"
#include "metadata.h"
#include "utils/logger.h"
#include "utils/stack_unwinder.h"

#ifdef __cplusplus
extern "C" {
#endif

typedef struct {
  /**
   * Records the version of the bugsnag NDK report being serialized to disk.
   */
  bsg_report_header report_header;
  /**
   * File path on disk where the next crash report will be written if needed.
   */
  char *event_path;
  /**
   * The pre-generated UUID of the next crash report.
   */
  char event_uuid[37];
  /**
   * File path on disk where the last run info will be written if needed.
   */
  char last_run_info_path[384];
  /**
   * The next value to be written to last run info if a crash occurs
   */
  char next_last_run_info[256];
  /**
   * The value of consecutiveLaunchCrashes, used when a crash occurs
   */
  int consecutive_launch_crashes;
  /**
   * Cache of static metadata and event info. Exception/time information is
   * populated at crash time.
   */
  bugsnag_event next_event;
  /**
   * Time when installed
   */
  time_t start_time;
  /**
   * Time when last re-entering foreground
   */
  time_t foreground_start_time;
  /**
   * true if a crash is currently being handled. Disallows multiple crashes
   * from being processed simultaneously
   */
  _Atomic bool handling_crash;
  /**
   * true if a handler has completed crash handling
   */
  bool crash_handled;

  bsg_on_error on_error;

  /**
   * Controls whether we should capture and serialize the state of all threads
   * at the time of an error.
   */
  bsg_thread_send_policy send_threads;

  /**
   * Static data set on app launch and never again modified.
   * Allocated dynamically, in JSON format.
   * On crash, this data gets dumped to a new file with the same name as the
   * event file + ".staticData.json".
   * On delivery, this data gets sent to the JVM alongside of the JSONified
   * event object.
   */
  const char *_Atomic static_json_data;

} bsg_environment;

/**
 * Invokes the user-supplied on_error callback, if it has been set. This allows
 * users to mutate the bugsnag_event payload before it is persisted to disk, and
 * to discard the report by returning false..
 *
 * @return true if the report should be delivered, false if it should be
 * discarded
 */
bool bsg_run_on_error();

/**
 * This must be called before handling a native crash to ensure that two crash
 * handlers don't run simultaneously. If this function returns falls, DO NOT
 * PROCEED WITH CRASH HANDLING!
 *
 * When done handling the crash, you must call bsg_finish_handling_crash()
 *
 * @return true if no other crash handler is already running.
 */
bool bsg_begin_handling_crash();

/**
 * Let the system know that you've finished handling the crash.
 */
void bsg_finish_handling_crash();

/** Fetches the Java-side event state: see bsg_fetch_event_java_state */
typedef void (*bsg_java_state_fetcher)(JNIEnv *env,
                                       bsg_event_java_state *state);

typedef enum {
  /** Bugsnag is not installed, so there was nothing to update */
  BSG_SYNC_STATE_NOT_APPLIED,
  /** The fetched state was applied in full */
  BSG_SYNC_STATE_APPLIED,
  /**
   * Setters kept changing the state on every attempt, so only the fields
   * without their own setter were applied (see bsg_apply_event_java_state)
   */
  BSG_SYNC_STATE_APPLIED_EXCEPT_SETTER_OWNED,
} bsg_sync_state_result;

/**
 * Copies the Java-side state into the next native event (the work of
 * NativeBridge.synchronizeState). The state is fetched with [fetch] while the
 * environment lock is NOT held. If a setter changes the state during the fetch,
 * the fetched state may be stale, so it is discarded and fetched again, for up
 * to three attempts in total.
 *
 * [fetch] is a parameter so that tests can simulate setters running
 * concurrently with the fetch. [attempts_made] (optional) receives the number
 * of fetches made.
 */
bsg_sync_state_result bsg_synchronize_java_state(JNIEnv *env,
                                                 bsg_java_state_fetcher fetch,
                                                 int *attempts_made);

/**
 * Returns the isLaunching value of the next native event, or false if Bugsnag
 * is not installed. Intended for tests.
 */
bool bsg_next_event_is_launching(void);

#ifdef __cplusplus
}
#endif
#endif // BUGSNAG_NDK_H
