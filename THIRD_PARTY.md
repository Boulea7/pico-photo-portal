# 素材来源与第三方许可

## 照片与预置场景

`assets/waterfall.jpg`、`autumn.jpg`、`snow.jpg`、`georgia.jpg` 和 `room.webp` 由本项目使用 OpenAI ImageGen，根据文字描述分别生成。四张风景图是虚构的示例画面，室内图供网页预览使用。参考视频由哔哩哔哩作者「辉辉剑神」发布，镜头分析链接到作者的原作。[参考视频](https://www.bilibili.com/video/BV1G2ypzjE7Q/) · [镜头记录](docs/fidelity.md)

在 OpenAI 与使用者之间，服务条款将输出权利在适用法律允许的范围内归给使用者。公开分享这些图像时，请保留 AI 生成的来源说明。[OpenAI 使用条款](https://openai.com/policies/row-terms-of-use/) · [服务协议第 4 节](https://openai.com/policies/services-agreement/) · [分享与发布说明](https://openai.com/policies/sharing-publication-policy/)

四组预置高斯场景以对应的风景图为输入。Depth Anything V2 Small 估计单张图像的相对深度，本项目再用图像颜色和估计的几何构造高斯。模型作者为 Lihe Yang、Bingyi Kang、Zilong Huang、Zhen Zhao、Xiaogang Xu、Jiashi Feng 和 Hengshuang Zhao。作者将 **Small 权重**以 Apache-2.0 发布。`depth_scene/setup` 从官方仓库下载固定版本并校验 SHA-256。[模型卡与版本](https://huggingface.co/depth-anything/Depth-Anything-V2-Small-hf/tree/5426e4f0f36572d16453bbda7a8389317b1bef99) · [作者的许可说明](https://github.com/DepthAnything/Depth-Anything-V2#license) · [许可全文](depth_scene/Depth-Anything-V2-Apache-2.0.txt)

重建环境在运行者的机器上安装 Transformers、PyTorch、NumPy 和 Pillow。各包的发行版保留自己的许可和所含组件的声明。[依赖清单](depth_scene/requirements.txt) · [Transformers](https://github.com/huggingface/transformers/blob/v4.57.6/LICENSE) · [PyTorch](https://github.com/pytorch/pytorch/blob/v2.9.1/LICENSE) · [NumPy](https://github.com/numpy/numpy/blob/v2.2.6/LICENSE.txt) · [Pillow](https://github.com/python-pillow/Pillow/blob/12.2.0/LICENSE)

四段环境配乐与抓取、放开两种提示音由项目代码合成。渲染器用固定随机种子、谐波、包络与滤波噪声生成采样，随后以 AAC 编码。项目未为原创音频单独指定公开许可。[声音制作记录](audio/README.md)

## 奶蛙大笑演示

演示输入以公开表情图《奶蛙仰头捧腹大笑》为角色参考，由 OpenAI ImageGen 扩绘周围场景。原图出自 WencueCryforme/NaiWa-Universe 的「奶蛙爆笑合集」，尺寸为 1200 × 1800，SHA-256 为 `1f77ea64239a4ecdcad7d6de30be9019123f7c1642f65d67182bee3f4a00ba9e`。[固定版本原图](https://github.com/WencueCryforme/NaiWa-Universe/blob/b717bc9980922b649815f4626c2f2b7949172d70/dist/meme/奶蛙爆笑合集/奶蛙仰头捧腹大笑.jpg) · [同系列大笑动图](https://github.com/WencueCryforme/NaiWa-Universe/blob/b717bc9980922b649815f4626c2f2b7949172d70/dist/meme/奶蛙爆笑合集/奶蛙捧腹大笑.gif)

上游采用 MIT 许可，版权通知署名为 Copyright (c) 2026 JularDepick。奶蛙图库也将这张图片逐件登记为 MIT。该许可覆盖上游可授权的二创内容，原角色的权利归各自权利人。[随附许可全文](docs/media/naiwa.LICENSE.txt) · [上游角色说明](https://github.com/WencueCryforme/NaiWa-Universe/blob/b717bc9980922b649815f4626c2f2b7949172d70/COPYRIGHT) · [图库单件记录](https://github.com/Nailong-Studio/NaiWa-Wallpaper/blob/ebfa08985edda8dd6b54ebdc2119d99ea868354d/laugh-gallery/奶蛙-仰头捧腹大笑.jpg.txt)

## 奶蛙图库

「奶蛙端上热饭」和「山谷里的巨型奶蛙」使用 Nailong-Studio/NaiWa-Wallpaper 的两张场景图。上游在每张图片的配套说明中注明自制及 MIT 许可，版权通知署名为 Copyright (c) 2026 Morningstar202604。图库使用这些图片及其单图重建的高斯场景。[随附许可全文](docs/media/naiwa-art.LICENSE.txt)

| 内置场景 | 原图与逐件许可 |
| --- | --- |
| 奶蛙端上热饭 | 围裙奶蛙站在两侧灶台之间，端着一碗冒热气的米饭。原图为 1536 × 2752。[固定版本原图](https://github.com/Nailong-Studio/NaiWa-Wallpaper/blob/ebfa08985edda8dd6b54ebdc2119d99ea868354d/art/奶蛙-艺术-06.png) · [逐件说明](https://github.com/Nailong-Studio/NaiWa-Wallpaper/blob/ebfa08985edda8dd6b54ebdc2119d99ea868354d/art/奶蛙-艺术-06.png.txt) |
| 山谷里的巨型奶蛙 | 前景是花草和岩石，山路通向云中的巨型奶蛙。原图为 3072 × 5504。[固定版本原图](https://github.com/Nailong-Studio/NaiWa-Wallpaper/blob/ebfa08985edda8dd6b54ebdc2119d99ea868354d/art/奶蛙-艺术-25.jpg) · [逐件说明](https://github.com/Nailong-Studio/NaiWa-Wallpaper/blob/ebfa08985edda8dd6b54ebdc2119d99ea868354d/art/奶蛙-艺术-25.jpg.txt) |

## Apple SHARP 研究适配器

`reconstruction/sharp/` 为单独运行的研究适配器。安装脚本从 Apple 的固定提交获取源代码，研究者另行提供检查点。Apple 的代码许可允许按其条款使用、修改和再分发源码或二进制。完整、原样再分发 Apple 软件时须保留许可通知和免责声明。上游还单列了各子组件的许可。版权归 Apple Inc.（2025 年）。[代码许可](https://github.com/apple-aiml-research/ml-sharp/blob/aed6527499ef91cba3b54c18d49a870f25947190/LICENSE) · [第三方声明](https://github.com/apple-aiml-research/ml-sharp/blob/aed6527499ef91cba3b54c18d49a870f25947190/ACKNOWLEDGEMENTS)

检查点适用独立的 Apple Machine Learning Research Model License Agreement。授权限于以推进科学知识和研究为唯一目的的非商业科学研究及学术开发，明确排除产品开发和商业利用。分发模型或模型衍生物需要随附该协议及 Apple 指定的署名，并标明对模型所做的修改。对于推理输出，协议将判断使用或再分发是否合适的责任交给使用者。公开样例的生成方法见上方 Depth Anything V2 Small 一节。[模型协议](https://github.com/apple-aiml-research/ml-sharp/blob/aed6527499ef91cba3b54c18d49a870f25947190/LICENSE_MODEL)

## 网页与头显

| 组件 | 用途与来源 |
| --- | --- |
| uqr 0.1.2 | 浏览器离线生成配对二维码，分发文件为 `web/viewer/vendor/uqr.js`。版权归 Project Nayuki、Anthony Fu（2023 年），适用 MIT。[上游项目](https://github.com/unjs/uqr) · [随附许可](web/viewer/vendor/uqr.LICENSE.txt) |
| Gradle Wrapper 8.13 | `android/gradlew`、`gradlew.bat` 和 Wrapper JAR 来自 Gradle，按 Apache-2.0 分发。JAR 内含 `META-INF/LICENSE`。Gradle 发布了 JAR 与发行包的校验值。[上游许可](https://github.com/gradle/gradle/blob/v8.13.0/LICENSE) · [官方 SHA-256](https://gradle.org/release-checksums/#8.13) |
| Khronos OpenXR Android Loader 1.1.65 | 头显通过 Khronos 的加载器连接设备 OpenXR 运行时。Maven AAR 标注 Apache-2.0。Android 版本还包含 jnipp（Mitchell Dowd，MIT）、JsonCpp（Baptiste Lepilleur 与 JsonCpp 作者，公共领域或 MIT 条款）和 Android JNI wrappers（Collabora，BSL-1.0）。[发行包](https://central.sonatype.com/artifact/org.khronos.openxr/openxr_loader_for_android/1.1.65) · [Khronos 许可说明](https://github.com/KhronosGroup/OpenXR-SDK-Source/blob/release-1.1.65/COPYING.adoc) · [APK 附带的声明](android/app/src/main/assets/licenses/) |
| ZXing Core 3.4.1 | Android 端生成配对二维码，版权归 ZXing 作者，适用 Apache-2.0。[上游许可](https://github.com/zxing/zxing/blob/zxing-3.4.1/LICENSE) |
| Android NDK | APK 链接 NDK 的 `android_native_app_glue`（Android Open Source Project，Apache-2.0）与 LLVM 的 `libc++_shared.so`（Apache-2.0 with LLVM Exceptions，含上游列出的其他许可）。Android SDK、NDK 和 Android Gradle Plugin 由构建者安装。[Native App Glue](https://android.googlesource.com/platform/ndk/+/master/sources/android/native_app_glue/) · [NDK r29 所用 LLVM 版本的 libc++ 许可](https://github.com/llvm/llvm-project/blob/386af4a5c64ab75eaee2448dc38f2e34a40bfed0/libcxx/LICENSE.TXT) · [Android SDK 条款](https://developer.android.com/studio/terms) |
| MiDaS v2.1 Small 与 Google LiteRT 1.4.2 | APK 内置 litert-community 的固定 FP16 转换版本，用于在头显上离线估计用户照片的深度。MiDaS 权重为 Intel ISL 的 MIT 许可，EfficientNet-Lite3 骨干为 Apache-2.0。LiteRT 推理库为 Apache-2.0。构建期模型准备脚本改编自 Boulea7 的 OpenStereo XR（MIT）。[固定版本模型卡](https://huggingface.co/litert-community/MiDaS-small/blob/60029dd423757afaed8f7a38fb4042b105ca1f6e/README.md) · [MiDaS](https://github.com/isl-org/MiDaS/tree/v2_1) · [APK 的出处与许可](android/app/src/main/assets/model-licenses/) |

iOS 配对工具使用 Apple 系统框架。PICO、OpenXR、Android 和 Apple 商标归各自权利人所有。
