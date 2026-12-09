# 从手机捏起照片，Vision Pro 的演示实际怎样工作

2026 年 12 月 10 日核对。**只演示已知照片，可以完全省掉手机配对。让用户带一张新照片，就需要一个明确的选图和传图入口。** 对第一次使用拾景的 iPhone 用户，可在局域网页面调用系统选图器。已经安装伴侣的用户，可在头显点手机名、在手机上确认一次，然后连续换图。头显内的虚拟二维码需要先投屏到实体屏幕，才能让手机相机扫到。[拾景现有手机入口](../demo.md#再次连接与其他入口) · [网页选图器](../../web/phone/index.html)

## 原视频、源码和 PICO 移植

| 证据 | 能复现的部分 | 还需要什么 |
| --- | --- | --- |
| B 站《手机照片拖动到 Vision Pro 生成 3D 场景》与作者说明 | 实看第一段 28.3 秒，手机上还显示秋树原图，右手指尖前已聚起粒团。32.8 秒，树、长椅和草地已铺在房间里。作者说明原图和点云事先载入。 | 从这些画面看不到选图、传输或推理用时。[B 站 28 秒](https://www.bilibili.com/video/BV1G2ypzjE7Q/?p=1&t=28) · [原作者说明](https://x.com/xbh_artist/status/2123223652514865302) |
| `xibihe/PinchDrop`，visionOS，主分支 11 月 21 日 | 头显选中场景后，将参考图与手机上**照片实际显示宽度**交给 ARKit `ImageTrackingProvider`，另用 `HandTrackingProvider` 读手势。手机只需显示同一张图，任何手机都可用。 | 换成自己的照片需预先配好高斯模型。原作代码和文档为 PolyForm Noncommercial 1.0.0，四组素材限随 PinchDrop 非商业使用。[跟踪源码](https://github.com/xibihe/PinchDrop/blob/fa87d7d5c636a48ecbf698dbabeb46c8a93025a4/Vision/App/StageRenderer.swift#L151-L175) · [导入与授权](https://github.com/xibihe/PinchDrop/blob/fa87d7d5c636a48ecbf698dbabeb46c8a93025a4/README.md#bring-your-own-photo) |
| PICO Space Pro | 原作者 12 月 5 日发了 Unity 移植演示。截至核对，其公开仓库只有 visionOS 分支和 v0.5.1 源码发布。另有独立项目 `JoeyXYi/PinchDropSpatial`，12 月 8 日提交，用 PICO Spatial SDK 6.2.8 打包四组场景，作者报告在 PICO OS 6.2.0 上验证。 | 这个 Kotlin 项目以指尖点三角定位，手机用系统相册显示指定原图，移动手机后重标。仓库给出 Gradle 构建步骤，采用 PolyForm Noncommercial，未见发布 APK。[作者 PICO 演示](https://x.com/xbh_artist/status/2129229443583660411) · [作者发布页](https://github.com/xibihe/PinchDrop/releases) · [独立移植的手机步骤](https://github.com/JoeyXYi/PinchDropSpatial/blob/60c039de67d0429a28e9a7852a720fb2baa0b735/README.md#从手机里的照片捏取) · [三点标定源码](https://github.com/JoeyXYi/PinchDropSpatial/blob/60c039de67d0429a28e9a7852a720fb2baa0b735/app/src/main/kotlin/com/pinchdrop/spatial/PhotoCornerCalibration.kt) |

## 任意照片怎样进入头显

- **同 Wi-Fi 的浏览器上传已有实例。** 社区 Quest 移植 `Xemo96Altyn/pinchdrop` 有 v1.0.0 APK。手机通过网页 `POST /upload` 提交，电脑生成场景，头显发现同网服务后读取图库。这个实现需要电脑和模型，代码为 PolyForm Noncommercial，Apple SHARP 权重仅授权非商业科学研究及学术开发，明确排除产品开发。可复用的设计是让手机负责选图，让接收端选择自己的重建器。[Quest 发布包](https://github.com/Xemo96Altyn/pinchdrop/releases/tag/v1.0.0) · [上传和发现协议](https://github.com/Xemo96Altyn/pinchdrop/blob/b2073567981c74a7e5552ad84c8a543cbdfbff13/tools/library_server.py#L7-L16) · [模型许可](https://github.com/apple-aiml-research/ml-sharp/blob/aed6527499ef91cba3b54c18d49a870f25947190/LICENSE_MODEL#L23-L29)
- **同一局域网里的伴侣可以用 Bonjour 发现。** 拾景 iOS 已用 `NWListener` 公布 `_pp-phone._tcp`，Android 可以用 DNS-SD 发现同一服务。Xcode 27 已弃用 Multipeer Connectivity。Apple 的 SharePlay 相册样例要求参与者加入会话，用 `PhotosPicker` 选图、`GroupSessionJournal` 分发，PICO 没有这一框架。Google 已让部分 Android 手机与 AirDrop 互传，其支持清单未列 PICO。开发者在 iPhone 与 Android 之间做 Wi-Fi Aware 的帖子也记录了配对成功而数据通路未建立的情形。[拾景广播端](../../ios/App/NearbyPhone.swift) · [Apple 网络迁移说明](https://developer.apple.com/documentation/technotes/tn3213-moving-from-multipeer-connectivity-to-network-framework) · [SharePlay 官方样例](https://developer.apple.com/documentation/groupactivities/creating-a-collaborative-photo-gallery-with-shareplay) · [Google 支持机型](https://www.android.com/quick-share/with-iphone/) · [Apple 开发者论坛实测](https://developer.apple.com/forums/thread/790195)

## 空间照片与单图重建

Apple 的空间照片可在双目图像中保存拍摄基线、水平视场和视差调整。拾景 iOS 对普通导入的 HEIC 取主图并转 JPEG，当前路径只保留一个视图。visionOS 26 的另一项能力是用 `ImagePresentationComponent.Spatial3DImage(contentsOf:)` 和 `generate()` 从普通单图生成空间场景。公开类型列出构造与生成接口，未列 PLY 导出。官方注明生成与观看需要真机。本次把 Apple 原样例用 Xcode 27.2、通用 visionOS 目标、无签名构建成 arm64 应用。PinchDrop 的合成手势与姿态回归也在 Mac 通过，独立编译它的 `Glow.metal` 时因本机缺少 Metal Toolchain 而停止，完整 PinchDrop 应用及头显体验未验证。[Apple 空间媒体格式](https://developer.apple.com/documentation/imageio/creating-spatial-photos-and-videos-with-spatial-metadata) · [拾景转码](../../ios/Shared/PhotoPreparation.swift) · [官方空间场景样例](https://developer.apple.com/documentation/realitykit/presenting-images-in-realitykit) · [PinchDrop 回归源码](https://github.com/xibihe/PinchDrop/blob/fa87d7d5c636a48ecbf698dbabeb46c8a93025a4/Vision/Tests/PhotoPickupChecks.swift)

独立的 Splat Studio 视频介绍了在 Vision Pro 本机选普通照片、生成高斯后用手检查场景的流程。另一位开发者在 Quest 3 实际跑过「单图 → 电脑生成 PLY → WebXR」，室内照片可用，复杂树叶场景即使减点仍可能超出头显负荷。拾景可用一张从未入库的室内照片和一张枝叶密集的照片，分别记录上传成功、场景就绪、松手后的帧耗时，再从侧面观察物体边缘。用预制秋树样片单独检验手机定位与捏取。[Splat Studio 视频](https://www.youtube.com/watch?v=zKRHNQZfV-U) · [Quest 3 作者实测](https://www.reddit.com/r/GaussianSplatting/comments/1qzd02z/single_photo_gaussian_splats_vr_headset_apple_ml/) · [拾景现有验证记录](../verification.md)
