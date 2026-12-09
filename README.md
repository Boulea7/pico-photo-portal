# 拾景 · Photo Portal

[![在真实应用中把手机里的洞穴照片展开成空间场景](docs/media/preview.jpg)](https://github.com/Boulea7/pico-photo-portal/releases/latest/download/PhotoPortal-demo.mp4)

[38 秒功能演示](https://github.com/Boulea7/pico-photo-portal/releases/latest/download/PhotoPortal-demo.mp4) · [按原片顺序看四次捏取和放置](https://github.com/Boulea7/pico-photo-portal/releases/latest/download/PhotoPortal-four-scenes.mp4) · [iPhone 系统相册分享实录](https://github.com/Boulea7/pico-photo-portal/releases/latest/download/PhotoPortal-iOS-Photos-Share.mp4)

在手机上选一张照片，用右手捏起里面的景物，在房间里松手。近处的树、长椅或积雪先出现，远景随后补齐。向侧面移动可以看出深度，低头仍能在手机上看到原图。

这个 PICO Space Pro 实验复现了辉辉剑神在 Vision Pro 上演示的动作。我们用 ImageGen 生成了洞穴瀑布、秋日长椅、雪夜街道和格鲁吉亚山道四张风景图，并为演示创作了配乐。[一分钟演示手卡](docs/demo.md) · [参考视频](https://www.bilibili.com/video/BV1G2ypzjE7Q/) · [分镜与验收记录](docs/fidelity.md)

## 用手机和 PICO 演示

1. 在 PICO 安装 [Android APK](https://github.com/Boulea7/pico-photo-portal/releases/latest/download/PhotoPortal.apk)，打开「拾景」。手机与头显连接同一个允许设备互访的 Wi-Fi。
2. 在头显点「手机直连此头显」。用手机浏览器打开头显显示的 `/phone/` 地址，输入八位配对码。若把头显投屏到显示器，手机也可以直接扫显示器上的二维码。
3. 在手机页面选择样片，或从系统相册挑一张自己的照片。手机会保留所选照片。
4. 点「进入空间」，按头显引导完成手机位置校准。右手在照片旁捏起、抬手，在前方松开。停在原处看前后层依次出现，再侧移半步观察遮挡与视差。
5. 在手机选下一张即可继续。iPhone 还可以从原生「照片」的分享菜单发送到拾景，这条路径需要安装 [iOS 伴侣和分享扩展](ios/)。

## 用电脑预演

需要 Node.js 22 或更新版本。已有四组预生成样片，第一次打开就可以观看。

```sh
npm start
```

打开 [本机观看页](http://127.0.0.1:8787/)，点「重演样片」。也可以打开「配对手机」扫码，用两台设备完成同一场投送。macOS 支持双击仓库里的 **Start Photo Portal.command**。

若要在电脑上重建自己的照片，先安装本地推理环境。首次安装会下载依赖和固定版本的模型，之后照片在本机处理。

```sh
./depth_scene/setup
```

服务默认监听 8787 端口。可通过 `PORT` 选择其他端口。若电脑有多张网卡，`PORTAL_PUBLIC_URL` 可指定手机能访问的本机局域网地址。配对链接和短码只展示给本场演示的参与者。局域网传输使用 HTTP，请使用自己信任的网络。

## 成像与交互

手机直连时，头显负责收图、推理与渲染。它使用 APK 内的 MiDaS Small 模型，Mac 路径使用 Depth Anything V2 Small。两者都用相对深度、图片颜色、局部表面方向与相机内参构造各向异性高斯。样片按照片内容的 SHA-256 匹配。两条路径共享场景格式，手机端也可以用触摸拖出照片。

原生空间视图使用 OpenXR 每眼的视图矩阵和投影矩阵。裸手路线读取拇指、食指与手掌姿态。照片需要校准到物理手机的位置，松手后场景保存在本次空间会话的坐标系里。桌面预演使用静态室内背景和可移动的虚拟相机。

在头显面板勾选「使用房间深度遮挡」并允许系统空间权限后，应用会尝试通过 `XR_META_environment_depth` 获取房间深度，按每眼的相机位姿重投影。取得有效双眼深度时，近处实物可以遮挡虚拟内容。运行时没有可用深度时，应用继续使用已跟踪的手部关节处理手部遮挡。[环境深度像素测试](tests/environment-depth/)

单图估深适合在原拍摄视角附近探看。视角变化大时，原图里看不到的背面与遮挡区可能出现空洞、拉伸或颜色延展。原片作者使用的 Apple SHARP 权重有单独的研究许可，科研适配器与默认演示管线分别提供。[默认重建实现](depth_scene/) · [SHARP 研究适配器](reconstruction/sharp/) · [素材与第三方许可](THIRD_PARTY.md)

## 已测到哪一步

| 环境 | 实测结果 |
| --- | --- |
| 两台 Android 15 ARM64 模拟器 | 发送端 Firefox 从系统图库选取两张未预置的照片，直接传给另一台的 Android APK。接收端在设备内运行 MiDaS，每张生成 119,568 个高斯。从系统选图确认到可用，首次测得 1.16 秒和 0.99 秒，重新选取山道图测得 0.83 秒。最终侧载包另外在一台模拟器收取同张 JPEG，0.61 秒完成重建。接收端下线与重新开启后，发送端附近列表也会更新。 |
| iPhone 17 Pro 模拟器，iOS 27.2 | 通过原生系统选图器发送山道照片，中继收到与原图相同的 779,968 字节。从系统「照片」打开另一张秋景，点「分享 → 拾景」，同一中继收到 900 × 900 的新图，手机回到「照片」。[iPhone 工程与安装](ios/) |
| iPhone 模拟器投到 Android APK | 在原生系统选图器选择一张未预置的 848 × 566 照片。Android 收到的 156,272 字节 JPEG 与独立编码结果完全一致，在设备端生成 119,992 个高斯。两种模拟器通过测试宿主的 TCP 端口转发互通。 |
| Mac 与手机网页 | 两端核对原图字节、撤回、松手和再次拿取。Mac 为另一张未预置的照片生成 180,000 个高斯，本次用时 3.16 秒。通过浏览器实际解码的二维码与手机配对入口一致。 |
| 原生 GLES 双目 | 将生产渲染器接入离屏 GPU，用合成手和两眼位姿核验近远视差、遮挡、持续捏持、按深度展开，以及松手后的空间位置。57 项检查全部通过。测试可从四组真实场景重新生成左右眼画面。[可复跑的测试](tests/native-render/) |
| PICO Space Pro 佩戴 | 本次开发时实体头显的调试通道离线。裸手命中率、实际透视和环境遮挡、佩戴帧率待在头显上测量。[逐镜复测方法](docs/fidelity.md) |

## 构建与核验

在仓库根目录运行 `npm test` 可测试手机投送服务的配对、授权、重连与重建。`npm run check:samples` 会验证随附的四组高斯场景。

Android 入口位于 `android/`，iPhone 工程位于 `ios/`。Android 构建可选用 JDK 17 或 21，另需 Android SDK 35、NDK 29.0.14206865 和 CMake 3.22.1。

```sh
cd android
./gradlew assembleDebug testDebugUnitTest
cd ..
python3 tests/check_release.py --apk android/app/build/outputs/apk/debug/app-debug.apk
```

`check_release.py` 会逐张核对照片与场景的摘要、检查全部高斯的坐标、尺度和旋转，并核验 APK 中的资源与仓库一致。

公开侧载样包使用 release 变体，关闭调试，并使用本地 Android 开发证书签名。复现此变体可在 `android/` 下运行 `./gradlew -PportalDemoSigning=true assembleRelease`。直接运行 `assembleRelease` 产生未签名包，方便维护者自行签署。
