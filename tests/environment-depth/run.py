#!/usr/bin/env python3
"""Exercise the production OpenXR depth provider and GLES pass without a headset.

macOS uses --angle PATH pointing at host libEGL.dylib and libGLESv2.dylib.
The Android NDK and Gradle-cached OpenXR headers are discovered after an APK
build, or can be selected with --ndk and --openxr (include directory).
"""

import argparse
import os
from pathlib import Path
import subprocess
import sys
import tempfile


HERE = Path(__file__).resolve().parent
NATIVE = HERE.parents[1] / 'android/app/src/main/cpp'


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--ndk', type=Path)
    parser.add_argument('--openxr', type=Path)
    parser.add_argument('--angle', type=Path)
    args = parser.parse_args()
    sdk = Path(os.environ.get('ANDROID_SDK_ROOT') or os.environ.get('ANDROID_HOME') or
               (Path.home() / ('Library/Android/sdk' if sys.platform == 'darwin' else 'Android/Sdk')))
    ndk = args.ndk or (Path(os.environ['ANDROID_NDK_HOME']) if 'ANDROID_NDK_HOME' in os.environ else
                       next(iter(sorted((sdk / 'ndk').glob('*'), reverse=True)), sdk / 'ndk'))
    headers = next(ndk.glob('toolchains/llvm/prebuilt/*/sysroot/usr/include'), None)
    if not headers:
        parser.error('Pass --ndk pointing to the Android NDK')
    gradle_cache = Path(os.environ.get('GRADLE_USER_HOME', Path.home() / '.gradle')) / 'caches'
    pattern = '*/transforms/*/transformed/openxr_loader_for_android-*/prefab/modules/headers/include/openxr/openxr.h'
    xr_header = next(gradle_cache.glob(pattern), None)
    xr = args.openxr or (xr_header.parents[1] if xr_header else Path('/usr/include'))
    if not (xr / 'openxr/openxr.h').is_file():
        parser.error('Pass --openxr pointing to the Khronos OpenXR include directory')
    env = os.environ.copy()
    with tempfile.TemporaryDirectory(prefix='portal-depth-') as folder:
        work = Path(folder)
        # Only borrow the portable headers. Host libc and C++ headers stay native.
        for name in ('EGL', 'GLES3', 'KHR', 'android', 'jni.h'):
            (work / name).symlink_to(headers / name)
        flags = ['-I', str(work), '-I', str(xr), '-I', str(NATIVE)]
        if sys.platform == 'darwin':
            angle = args.angle or sdk / 'emulator/lib64/gles_angle'
            if not (angle / 'libGLESv2.dylib').is_file() or not (angle / 'libEGL.dylib').is_file():
                parser.error('Pass --angle pointing to host ANGLE dylibs with a Metal backend')
            flags += ['-L', str(angle)]
            env['DYLD_LIBRARY_PATH'] = str(angle)
        else:
            env.setdefault('EGL_PLATFORM', 'surfaceless')
        exe = work / 'environment-depth'
        subprocess.run([env.get('CXX', 'c++'), '-std=c++17', '-O2', '-DXR_USE_GRAPHICS_API_OPENGL_ES',
                        *flags, str(HERE / 'verify.cpp'), str(NATIVE / 'environment_depth.cpp'),
                        str(HERE / 'optical_pickup_test.cpp'), str(NATIVE / 'optical_pickup.cpp'), str(NATIVE / 'screen_photo.cpp'),
                        '-lEGL', '-lGLESv2', '-o', str(exe)], check=True)
        return subprocess.run([str(exe)], env=env).returncode


if __name__ == '__main__':
    sys.exit(main())
