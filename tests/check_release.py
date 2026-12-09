"""Verify the demo assets and, for an APK, its PICO entry points and packaged content."""

import argparse
import hashlib
import json
import math
import os
from pathlib import Path
import shutil
import struct
import subprocess
import sys
import xml.etree.ElementTree as ET
from zipfile import ZipFile


ROOT = Path(__file__).resolve().parents[1]
ASSETS = ROOT / "assets"
SPLAT = struct.Struct("<6f8B")
ANDROID = "{http://schemas.android.com/apk/res/android}"
NAME = ANDROID + "name"
NAIWA_NOTICES = {"naiwa.LICENSE.txt": "JularDepick", "naiwa-art.LICENSE.txt": "Morningstar202604"}


def require(condition, message):
    if not condition:
        raise ValueError(message)


def check_scene(photo):
    slug = photo["id"]
    source = ASSETS / f"{slug}.jpg"
    folder = ASSETS / "scenes" / slug
    metadata = folder / "scene.json"
    geometry = folder / "scene.splat"
    info = json.loads(metadata.read_text())
    image = source.read_bytes()
    digest = hashlib.sha256(image).hexdigest()
    declared_size = photo.get("bytes", len(image))
    require(isinstance(declared_size, int) and declared_size == len(image), f"{slug} catalog byte count mismatch")
    require(photo["url"] == f"/assets/{source.name}", f"{slug} URL mismatch")
    require(digest == photo["sha256"] == info["sourceSha256"], f"{slug} source mismatch")
    data = geometry.read_bytes()
    require(hashlib.sha256(data).hexdigest() == info["splatSha256"], f"{slug} geometry digest mismatch")
    require(info["format"] == "splat32" and info["coordinateSystem"] == "opencv", f"{slug} unsupported scene")
    require(info["stride"] == SPLAT.size and info["count"] * SPLAT.size == len(data),
            f"{slug} record count/stride mismatch")
    require(info["camera"]["fx"] > 0 and info["camera"]["fy"] > 0, f"{slug} invalid camera")

    depths = []
    directional = 0
    for x, y, z, sx, sy, sz, red, green, blue, alpha, qw, qx, qy, qz in SPLAT.iter_unpack(data):
        require(all(map(math.isfinite, (x, y, z, sx, sy, sz))) and min(z, sx, sy, sz) > 0,
                f"{slug} invalid position or extent")
        norm = math.sqrt(sum(((q - 128) / 128) ** 2 for q in (qw, qx, qy, qz)))
        require(0.96 < norm < 1.04, f"{slug} invalid rotation")
        if alpha:
            depths.append(z)
            directional += max(sx, sy, sz) > min(sx, sy, sz) * 1.2
    require(len(depths) >= 1000 and directional > 0, f"{slug} has no usable surface")
    depths.sort()
    near = depths[len(depths) * 5 // 100]
    far = depths[len(depths) * 95 // 100]
    # With parallel cameras lateral disparity scales with inverse depth.
    # A coplanar photo card would have the same disparity at both quantiles.
    require(far > near * 1.05, f"{slug} has no meaningful depth separation")
    print(f"{slug:<10} {info['count']:>7,} Gaussians   near/far disparity ratio {far/near:.2f}")
    return [source, metadata, geometry]


def find_apkanalyzer(apkanalyzer):
    apkanalyzer = apkanalyzer or shutil.which("apkanalyzer")
    if not apkanalyzer:
        sdk = Path(os.environ.get("ANDROID_HOME") or os.environ.get("ANDROID_SDK_ROOT") or
                   Path.home() / ("Library/Android/sdk" if sys.platform == "darwin" else "Android/Sdk"))
        bins = sorted((sdk / "cmdline-tools").glob("*/bin"), reverse=True)
        apkanalyzer = shutil.which("apkanalyzer", path=os.pathsep.join(map(str, bins)))
        require(apkanalyzer, "Install Android SDK Command-Line Tools or pass --apkanalyzer PATH")
    return apkanalyzer


def has_named(node, path, value):
    return node.find(f"{path}[@{NAME}='{value}']") is not None


def metadata(node):
    return {item.get(NAME): item.get(ANDROID + "value") for item in node.findall("meta-data")}


def check_photo_intents(filters, router):
    for action, scheme in [("android.intent.action.SEND", None), ("android.intent.action.VIEW", "content")]:
        owners = set()
        handles_all_images = False
        for component, intent in filters:
            if (component.get(ANDROID + "exported") != "true" or not has_named(intent, "action", action)
                    or not has_named(intent, "category", "android.intent.category.DEFAULT")):
                continue
            data = intent.findall("data")
            schemes = {item.get(ANDROID + "scheme") for item in data if ANDROID + "scheme" in item.attrib}
            if schemes and scheme not in schemes:
                continue
            types = {item.get(ANDROID + "mimeType", "") for item in data}
            if any(t.startswith("image/") or t == "*/*" for t in types):
                owners.add(component)
                any_provider = all(ANDROID + "host" not in item.attrib for item in data)
                if component is router and "image/*" in types and any_provider:
                    handles_all_images = True
        require(owners == {router} and handles_all_images,
                f"APK {action} for shared photos must resolve only to MainActivity and accept image/*")


def check_activities(app, package):
    activities = [item for item in app if item.tag in {"activity", "activity-alias"}]
    filters = [(item, intent) for item in activities for intent in item.findall("intent-filter")]

    def activity(short_name, exported):
        names = {short_name, "." + short_name, package + "." + short_name}
        matches = [item for item in app.findall("activity") if item.get(NAME) in names]
        require(len(matches) == 1 and matches[0].get(ANDROID + "exported") == exported
                and matches[0].get(ANDROID + "enabled") != "false",
                f"APK must enable {short_name} with android:exported={exported}")
        return matches[0]

    router = activity("MainActivity", "true")
    activity("PhoneSenderActivity", "false")
    xr = activity("PortalXrActivity", "false")
    main = "android.intent.action.MAIN"
    for category, expected in [("android.intent.category.LAUNCHER", router),
                               ("org.khronos.openxr.intent.category.IMMERSIVE_HMD", xr)]:
        matches = [(item, intent) for item, intent in filters if has_named(intent, "category", category)]
        require({item for item, _ in matches} == {expected},
                f"APK category {category} must belong only to {expected.get(NAME)}")
        require(any(has_named(intent, "action", main) for _, intent in matches),
                f"APK {expected.get(NAME)} must declare MAIN and {category} in the same intent filter")
    check_photo_intents(filters, router)

    # The Spatial SDK discovers the default window by querying MAIN activities with a container ID.
    prefix = "pico.spatial.windowcontainer."
    containers = {item for item, intent in filters if has_named(intent, "action", main)
                  and has_named(item, "meta-data", prefix + "id")}
    require(containers == {router}, "MainActivity must host the default Spatial window directly on PICO")
    old_library = {"PhotoLibraryActivity", ".PhotoLibraryActivity", package + ".PhotoLibraryActivity"}
    require(not any(item.get(NAME) in old_library for item in activities),
            "APK still declares a separate PhotoLibraryActivity")
    window = metadata(router)
    for key, value in {"id": "PhotoPortalLibrary", "style": "1", "defaultsize": "660x468",
                       "defaultsize.unit": "dp", "worldscaletype": "1", "materialbackground": "1"}.items():
        require(window.get(prefix + key) == value, f"APK Spatial window must declare {key}={value}")
    require(metadata(xr).get("android.app.lib_name") == "photoportal", "APK OpenXR activity lost its native entry")


def check_manifest(manifest):
    app = manifest.find("application")
    require(app is not None and app.get(ANDROID + "enabled") != "false", "APK application missing or disabled")
    settings = metadata(app)
    require(settings.get("pvr.app.type") != "vr",
            "Photo Portal's shared phone and Spatial launcher conflicts with application pvr.app.type=vr")
    require(settings.get("enable_vst") == "1", "APK missing application enable_vst=1 for PICO passthrough")
    require(settings.get("pico.spatial.isspatial") == "1" and settings.get("pico.spatial.sdk_version_string")
            and has_named(app, "provider", "com.pico.spatial.ui.design.SpatialUIProvider"),
            "APK missing merged PICO Spatial SDK metadata or UI provider")
    check_activities(app, manifest.attrib["package"])

    required_permissions = {"android.permission.INTERNET", "android.permission.ACCESS_NETWORK_STATE",
                            "android.permission.CHANGE_WIFI_MULTICAST_STATE", "android.permission.CAMERA",
                            "com.picovr.permission.HAND_TRACKING",
                            "com.picovr.permission.EYE_TRACKING", "com.picovr.permission.SPATIAL_DATA",
                            "org.khronos.openxr.permission.OPENXR", "org.khronos.openxr.permission.OPENXR_SYSTEM"}
    requested = {item.get(NAME) for item in manifest if item.tag in {"uses-permission", "uses-permission-sdk-23"}}
    require(required_permissions <= requested, f"APK missing permissions {sorted(required_permissions - requested)}")
    broad_access = {"READ_EXTERNAL_STORAGE", "WRITE_EXTERNAL_STORAGE", "MANAGE_EXTERNAL_STORAGE", "READ_MEDIA_IMAGES",
                    "READ_MEDIA_VIDEO", "ACCESS_MEDIA_LOCATION", "ACCESS_FINE_LOCATION", "ACCESS_COARSE_LOCATION",
                    "ACCESS_BACKGROUND_LOCATION"}
    unexpected = requested & {"android.permission." + permission for permission in broad_access}
    require(not unexpected, f"Selected-photo sharing must not request broad media or location access: {sorted(unexpected)}")
    sdk = manifest.find("uses-sdk")
    require(sdk is not None and int(sdk.attrib[ANDROID + "minSdkVersion"]) <= 29,
            "APK minSdkVersion must allow Android 10 phones")
    gles = [item for item in manifest.findall("uses-feature") if ANDROID + "glEsVersion" in item.attrib]
    require(any(int(item.get(ANDROID + "glEsVersion"), 0) == 0x30000 for item in gles) and
            all(item.get(ANDROID + "required") == "false" for item in gles), "APK must declare GLES 3 as optional")
    for feature in ("android.hardware.vr.headtracking", "com.oculus.feature.PASSTHROUGH",
                    "android.hardware.camera", "android.hardware.camera.autofocus"):
        node = manifest.find(f"uses-feature[@{NAME}='{feature}']")
        require(node is not None and node.get(ANDROID + "required") == "false",
                f"APK must declare {feature} as optional")

    authorities = {authority for provider in manifest.findall("queries/provider")
                   for authority in provider.get(ANDROID + "authorities", "").split(";")}
    for broker in ("org.khronos.openxr.runtime_broker", "org.khronos.openxr.system_runtime_broker"):
        require(broker in authorities, f"APK missing OpenXR loader provider query for {broker}")
    for action in ("org.khronos.openxr.OpenXRRuntimeService", "org.khronos.openxr.OpenXRApiLayerService"):
        require(has_named(manifest, "queries/intent/action", action),
                f"APK missing OpenXR loader service query for {action}")


def check_package(apk_path, files, apkanalyzer=None):
    analyzer = find_apkanalyzer(apkanalyzer)
    manifest = ET.fromstring(subprocess.check_output([analyzer, "manifest", "print", apk_path]))
    check_manifest(manifest)
    launcher = manifest.attrib["package"] + ".MainActivity"
    code = subprocess.check_output([analyzer, "dex", "code", "--class", launcher,
                                    "--method", "onCreate(Landroid/os/Bundle;)V", apk_path], text=True)
    install_window = "Lcom/pico/spatial/ui/platform/stub/delegate/SpatialActivityDelegate;->setSpatialContent()V"
    require(any("invoke-" in line and install_window in line for line in code.splitlines()),
            "APK MainActivity.onCreate must install its Spatial window through the PICO SDK delegate")
    print("APK launcher handles photo intents and installs the PICO window, with internal phone and OpenXR activities.")
    content = {f"assets/{f.relative_to(ASSETS)}": f for f in files}
    content.update({f"assets/phone/{f.name}": f for f in (ROOT / "web" / "phone").iterdir()
                    if f.is_file() and f.suffix in {".html", ".js", ".css"} and ".test." not in f.name})
    content.update({f"assets/licenses/{name}": ROOT / "docs/media" / name for name in NAIWA_NOTICES})
    with ZipFile(apk_path) as apk:
        entries = set(apk.namelist())
        for name, local in content.items():
            require(name in entries and apk.read(name) == local.read_bytes(), f"APK differs at {name}")
        required = {"lib/arm64-v8a/libphotoportal.so", "lib/arm64-v8a/libopenxr_loader.so"}
        require(required <= entries, f"APK missing libraries {required - entries}")
        require(any(name.endswith(".tflite") for name in entries), "APK missing the local depth model")
    print(f"APK matches {len(content)} source assets and contains the native XR libraries and depth model.")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--apk", type=Path)
    parser.add_argument("--apkanalyzer", help="Path to the Android SDK apkanalyzer executable")
    args = parser.parse_args()
    catalog = ASSETS / "catalog.json"
    photos = json.loads(catalog.read_text())["photos"]
    require([photo["id"] for photo in photos] ==
            ["waterfall", "autumn", "snow", "georgia", "naiwa-laugh", "naiwa-kitchen", "naiwa-valley"],
            "Reference scene sequence changed")
    require(len({photo["sha256"] for photo in photos}) == len(photos), "Catalog contains duplicate source images")
    for name, author in NAIWA_NOTICES.items():
        notice = (ROOT / "docs/media" / name).read_text()
        require(notice.startswith("MIT License") and f"Copyright (c) 2026 {author}" in notice
                and "Permission is hereby granted" in notice and "THE SOFTWARE IS PROVIDED" in notice,
                f"{name} must carry the original MIT notice for {author}")
    files = [catalog]
    for photo in photos:
        files.extend(check_scene(photo))
    if args.apk:
        files.extend((ASSETS / "audio").glob("*.m4a"))
        check_package(args.apk, files, args.apkanalyzer)


if __name__ == "__main__":
    main()
