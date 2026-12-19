# 参与开发拾景

## 选择要调试的入口

默认的「拾取眼前照片」在头显主动取景，把确认的裁片交给本机重建。复测时将相册照片放大到可辨认的局部，记录摄像头权限、设备实际返回的画面、裁片范围和真实佩戴结果。[眼前照片操作](docs/demo.md#拾取眼前照片)

要调试从手机浏览器发送照片文件，先在 Mac 的仓库根目录启动中继，需要 Node.js 22 或更新版本。

```sh
npm start
```

手机浏览器打开终端打印的 `/nearby/` 完整地址并选图。在头显「连接手机」里点网页显示的名称，在手机上点「允许并发送这张照片」。先核对头显收到的照片，再点「对齐并拾取」，依次标定手机相框 1 左上、2 右上、3 右下三个角标的中心。系统投送到 Mac、手机伴侣、LocalSend 和固定显示器演练可分别复测。[两端操作手卡](docs/demo.md#手机与头显) · [传输路线与验收清单](docs/research/README.md)

只有电脑时，打开观看页，点「重演样片」。样片的高斯数据已随仓库提供。电脑处理自选照片需先运行 `./depth_scene/setup`。[本机观看页](http://127.0.0.1:8787/) · [本地重建环境](depth_scene/README.md)

## 找到要改的部分

| 要改什么 | 对应入口 |
| --- | --- |
| 从实体屏幕拾取画面，确认裁片 | [沉浸相机与帧时刻](android/app/src/main/cpp/screen_camera.cpp) · [捏住冻结与确认](android/app/src/main/cpp/optical_pickup.cpp) · [窗口分流](android/app/src/main/kotlin/io/github/boulea7/photoportal/PhotoLibraryHost.kt) · [SpatialML 取样](android/app/src/main/kotlin/io/github/boulea7/photoportal/SpatialWindowCamera.kt) · [手工校正与确认](android/app/src/main/kotlin/io/github/boulea7/photoportal/WindowPhotoPickup.kt) |
| 从 Mac 发送刚接收的单张系统投送照片 | [Mac 接收与 Finder 拖入](macos/README.md) · [文件选择与启动](macos/send-selected-photo.command) · [同意与收件回执](macos/send-selected-photo.mjs) |
| 普通 Android 手机选图、系统分享与同意邀请 | [手机发送页](android/app/src/main/java/io/github/boulea7/photoportal/PhoneSenderActivity.java) · [本机名称广播](android/app/src/main/java/io/github/boulea7/photoportal/sender/) |
| iPhone 原生选图、附近发现与系统分享 | [伴侣工程、签名与测试说明](ios/README.md) |
| 手机网页选图、同意邀请、原图角标和电脑端观看 | [默认附近照片页](web/nearby/) · [附近会话中继](server/nearby.mjs) · [八位码手机页](web/phone/) · [观看页](web/viewer/) · [WebGL 绘制](web/gl/) |
| 配对、上传、事件与重建任务 | [Node.js 中继](server/) · [Android 直连服务](android/app/src/main/java/io/github/boulea7/photoportal/direct/) |
| 从照片生成高斯 | [头显 MiDaS 与几何生成](android/app/src/main/java/io/github/boulea7/photoportal/depth/) · [电脑端模型与场景格式](depth_scene/README.md) |
| 头显照片面板、首次权限、三点标定与双眼渲染 | [PICO 空间照片库与控件](android/app/src/main/kotlin/io/github/boulea7/photoportal/) · [系统权限处理](android/app/src/main/java/io/github/boulea7/photoportal/SpatialPermissions.java) · [OpenXR、手部输入与 GLES](android/app/src/main/cpp/) |

## 验证改动

下列命令均从仓库根目录运行。测试中继和样片需要 Node.js 22+ 与 Python 3。

```sh
npm test
npm run check:samples
```

`npm test` 包含 Mac 单图发送测试，并用本机临时中继测试网页邀请与同意、选片回执、配对、上传、断线重连和重建任务的状态变化。`check:samples` 核对随附原图和点云的 SHA-256、点数、坐标、尺度与旋转。处理任意新照片时的推理速度需要用对应的重建引擎测量。[附近网页测试](server/nearby.test.mjs) · [中继测试](server/relay.test.mjs) · [样片检查内容](tests/check_release.py)

### Android 构建与 APK 核对

使用 JDK 17 或 21、Android SDK 35、NDK `29.0.14206865` 和 CMake `3.22.1`。安装 Android SDK Command-Line Tools 以提供核对 APK 所需的 `apkanalyzer`。配置本机 Android SDK 后，用仓库内的 Gradle Wrapper 构建。首次构建会准备依赖和固定摘要的 MiDaS 模型。本机已有对应 `.tflite` 文件时，可用 `-PportalDepthModel=/absolute/path/to/model.tflite` 指定它。[Gradle 配置](android/app/build.gradle) · [模型准备脚本](android/tools/prepare_depth_model.py)

```sh
./android/gradlew -p android assembleDebug testDebugUnitTest
python3 tests/check_release.py --apk android/app/build/outputs/apk/debug/app-debug.apk
```

第二条命令从 APK 读取最终清单，核对手机与头显的启动入口、图片分享与打开方式、PICO 空间窗口和独立的 OpenXR 入口、透视及运行时声明。它也会比对七组照片和场景、音频、手机网页及两份奶蛙素材的许可，并检查原生 XR 库和深度模型。若工具装在自定义目录，可加 `--apkanalyzer /path/to/apkanalyzer`。

需要复现公开侧载样包时，运行 `./android/gradlew -p android -PportalDemoSigning=true assembleRelease`。该 release 变体使用本地 Android 开发证书签名并关闭调试。省略 `-PportalDemoSigning=true` 会生成供自行签署的未签名包。

### 按改动补充测试

| 改动范围 | 如何复测 |
| --- | --- |
| 屏幕四角检测与光学裁片 | 先运行下方合成图回归，再打开实体相册中的一张照片。在沉浸空间记录捏合后系统是否返回图像与内参。在共享空间记录倒计时后的单帧预览、四角校正及确认后的本机重建。注明此次实际经过的路线和裁片范围。[测试夹具](tests/screen-photo/verify.cpp) · [戴机验证](docs/verification.md#从实体屏幕拾取眼前照片) |
| 系统投送给 Mac 后转交头显 | 在 macOS 运行 `node --test macos/send-selected-photo.test.mjs`，覆盖单文件、拒绝、读回与回执。实体手机到 Mac 的隔空投送或兼容 Quick Share 需实际操作后分别记录。[系统照片投送步骤](docs/demo.md#从手机系统投送给-mac) |
| Android 手机的发现、选图或系统分享 | 在普通 Android 上分别经「选择照片」和系统相册的分享菜单送入一张单图。让接收端点手机名，在手机同意后核对接收图片。再试拒绝、结束共享与再次邀请，记录两端和局域网条件。[Android 手机发送页](android/app/src/main/java/io/github/boulea7/photoportal/PhoneSenderActivity.java) |
| iPhone 配对、照片处理、系统分享 | macOS 安装 Xcode 后运行 `./ios/check.sh`，用临时中继核对选图编码与投送。构建 App 和分享扩展、从系统「照片」操作的步骤见 [iPhone 工程](ios/README.md#验证)。 |
| LocalSend 导入 | 运行 `./android/gradlew -p android :app:testDebugUnitTest --tests '*.LocalSendClientTest'`。另在官方 LocalSend 图形应用用「通过链接分享」选两张图，先拒绝一次，再同意并在拾景只选第二张，比较接收字节。开启 PIN 后再试一步。[客户端测试](android/app/src/test/java/io/github/boulea7/photoportal/localsend/LocalSendClientTest.java) · [官方应用互通记录](docs/research/localsend.md) |
| 桌面单图重建 | 完成 `./depth_scene/setup` 后运行 `depth_scene/.venv/bin/python -m unittest discover -s depth_scene/tests -v`。另用自己的图片调用生成器，查看输出的 `scene.json` 和 `scene.splat`。[参数与输出格式](depth_scene/README.md) |
| PICO 照片窗口与眼手控件 | 在 PICO Developer Center 选中测试头显，按指南检查系统空间窗口、视线悬停、捏合选中、键盘焦点和关闭浮层。[窗口与戴机复测步骤](docs/design-spatial.md) |
| 双目视差、捏取、遮挡 | 按平台配置 EGL/GLES，运行[原生离屏测试](tests/native-render/README.md)，查看输出目录中的 `report.md`、`results.json` 和左右眼帧。房间深度改动另跑 `python3 tests/environment-depth/run.py`，脚本支持 `--ndk`、`--openxr` 和 macOS 的 `--angle`。[环境深度像素测试](tests/environment-depth/run.py) |

屏幕识别回归使用 C++17 编译器。只需 Python 3 即可运行合成测试。使用安装了 Pillow 的重建环境可加入仓库的四张风景图。

```sh
python3 tests/screen-photo/run.py --synthetic-only
depth_scene/.venv/bin/python tests/screen-photo/run.py --sanitize
```

### 手机网页的图片核对

修改[图片处理](web/phone/photos.js)时，分别选一张仓库样片、一张带定位信息的普通 JPEG 和一张需要旋转的照片。样片比对原文件，普通 JPEG 核对方向和分辨率，并确认定位信息已移除，转码图片检查显示方向和最长边是否在 3,072 像素以内。核对传输完整性时，比对网页实际发出的文件与头显收到的文件。PR 只记录比较结果，避免附上私人照片或定位信息。

## 提交时说明验证范围

在 Pull Request 里写明用户从哪个入口操作、原先看到什么、改动后应看到什么。列出实际执行的命令和结果。涉及交互时，给出测试日期、设备或模拟器、系统和构建版本、所用样片与输入方式。对抓取命中率或耗时给出次数及计时起止点。改动素材时请保留来源说明。[素材与第三方许可](THIRD_PARTY.md)

| 验证环境 | 适合记录的证据 |
| --- | --- |
| 佩戴实体头显 | 配对与三点标定、裸手抓放次数、移动头部后的稳定性、透视与实物遮挡。写明是否实际佩戴以及哪些现象可从目镜或录屏看见。[戴机复测步骤](docs/fidelity.md#戴机时如何复测) |
| 实体设备安装或启动检查 | 设备型号、APK 构建、系统实际打开的 Activity，是否成功进入或退出。另列需佩戴确认的画面与手势。 |
| 模拟器或浏览器 | 发送端与接收端各自的平台、真实使用的网络路径、相册入口、是否收到对应图片。端口转发和模拟触摸都注明。 |
| 离屏渲染 | GPU 与后端、输入的照片与合成姿态、左右眼帧或像素比较结果。将使用的房间背景、虚拟手机和头手输入写入录像说明。 |

需要参照已有记录时，可按环境查阅[验证记录](docs/verification.md)。
