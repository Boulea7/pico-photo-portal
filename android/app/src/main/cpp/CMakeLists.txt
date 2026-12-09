cmake_minimum_required(VERSION 3.22)
project(PhotoPortal LANGUAGES C CXX)

find_package(OpenXR REQUIRED CONFIG)

set(glue_dir "${ANDROID_NDK}/sources/android/native_app_glue")
add_library(photoportal SHARED
    "${glue_dir}/android_native_app_glue.c"
    xr_runtime.cpp
    xr_input.cpp
    xr_graphics.cpp
    environment_depth.cpp
    optical_pickup.cpp
    screen_camera.cpp
    screen_photo.cpp
    phone_alignment.cpp
    scene_renderer.cpp
)
target_include_directories(photoportal PRIVATE "${glue_dir}")
target_compile_features(photoportal PRIVATE cxx_std_17)
target_compile_definitions(photoportal PRIVATE XR_USE_PLATFORM_ANDROID XR_USE_GRAPHICS_API_OPENGL_ES)
target_link_libraries(photoportal PRIVATE OpenXR::openxr_loader EGL GLESv3 android log)
