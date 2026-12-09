# 原生双目离屏验收

用项目的 Android C++ 渲染器、GLSL 和手机标定逻辑创建 GLES 3 离屏帧。输入包括四套实际照片与配套的 32 字节高斯资产、一个已知深度的双色对照、脚本给定的双目与手部姿态。脚本调用生产公开接口，依次模拟手机标定、图片右侧捏取、移动、松手和头部横移。

## 运行

需要 C++17、Python 3、NumPy、Pillow、EGL/GLES 3。录屏使用 ffmpeg 和 ffprobe。Linux 可使用 Mesa 的 surfaceless EGL。

```sh
python3 tests/native-render/run.py --out /tmp/portal-stereo --movie georgia
```

macOS 用 Android NDK 中的 Khronos 头文件和 Android Emulator 提供的 ARM64 host ANGLE dylib。将路径替换为本机安装目录。

```sh
python3 tests/native-render/run.py --out /tmp/portal-stereo --movie georgia \
  --ndk /path/to/installed/ndk --angle /path/to/emulator/lib64/gles_angle
```

`--samples control waterfall` 可只运行指定场景。完整运行还会处理秋日长椅、雪街和格鲁吉亚山道。程序校验原图 SHA-256、模型长度及模型摘要，构建和中间原始像素均放在输出目录的临时子目录中。

## 产物

- `report.md` 记录渲染设备、通过项、各景测量、标色实验以及录屏链接。`results.json` 包含源码摘要、实际资产摘要、每眼定位与检查结果。
- 每景的 `placed-left.png`、`placed-right.png` 是原色 FBO 回读。`measured-disparity.jpg` 在相同裁切范围内标出匹配的两处纹理。表内像素位移使用原始 640 × 512 坐标。
- `hand-depth-comparison.jpg` 从左至右显示基准、合成前手和合成后手。在同一射线经过样片的位置放置 26 关节，分别读取中眼和左右眼颜色与 alpha。
- `tagged-depth-reveal.jpg` 使用真实模型的一份 RGB 标色拷贝。点的位置、尺度、透明度和旋转保持原始值。红色为源深度最近 15%，青色为最远 15%。
- 为 `--movie` 选中的样片写出 24 fps 的中眼和并排双眼 MP4。视频中的手机为原生虚拟手机，底色来自导出时的合成。

这项验收覆盖 CPU 渲染状态与生产 GLES 像素。实际传感器、OpenXR 运行时的原生跟踪、透视相机、成像延迟与 PICO 目镜内体验需真机佩戴实测。
