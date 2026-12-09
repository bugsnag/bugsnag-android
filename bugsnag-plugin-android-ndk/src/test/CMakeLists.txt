include_directories(
    ../main/jni
    ../main/jni/deps
    cpp
    cpp/deps
)
add_library(bugsnag-ndk-test SHARED
    cpp/main.c
    cpp/test_utils_string.c
    cpp/test_utils_serialize.c
    cpp/test_serializer.c
    cpp/test_breadcrumbs.c
    cpp/test_bsg_event.c
    cpp/test_featureflags.c
    cpp/test_java_state.c
    cpp/test_sync_state.c
    cpp/test_bsg_event.c
    cpp/UnwindTest.cpp
    cpp/parson/parson.h
)
target_link_options(bugsnag-ndk-test PRIVATE "-Wl,-z,max-page-size=16384")
target_link_libraries(bugsnag-ndk-test bugsnag-ndk)
