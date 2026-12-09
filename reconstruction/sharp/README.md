# SHARP 独立研究适配器

本目录供研究者单独运行 Apple SHARP。Apple 对源代码和模型采用两份许可。模型许可把用途限定为非商业科学研究和学术开发，明确排除产品开发及商业产品或服务。公共演示、预置资产生成和默认上传服务均使用项目的其他重建引擎。[Apple 源码许可](https://github.com/apple-aiml-research/ml-sharp/blob/aed6527499ef91cba3b54c18d49a870f25947190/LICENSE) · [Apple 模型许可](https://github.com/apple-aiml-research/ml-sharp/blob/aed6527499ef91cba3b54c18d49a870f25947190/LICENSE_MODEL)

## 在独立研究中运行

从仓库根目录执行。`setup` 需要 `uv`，按固定提交的依赖清单安装 Python 3.13 研究环境。源码、原许可文件和虚拟环境位于 `${PICO_SHARP_HOME:-${XDG_CACHE_HOME:-$HOME/.cache}/pico-photo-portal/sharp}`。研究者按官方说明自行取得权重，用 `--checkpoint` 传入本机文件。适配器调用官方 `create_predictor`、`predict_image` 和 `save_ply`。[官方安装与权重说明](https://github.com/apple-aiml-research/ml-sharp/tree/aed6527499ef91cba3b54c18d49a870f25947190) · [上游第三方声明](https://github.com/apple-aiml-research/ml-sharp/blob/aed6527499ef91cba3b54c18d49a870f25947190/ACKNOWLEDGEMENTS)

```sh
reconstruction/sharp/setup
reconstruction/sharp/generate --checkpoint /path/to/research-checkpoint.pt \
  --input research-photo.jpg --output research-scene --device auto
```

`--device auto` 依次选取可用的 CUDA、MPS 或 CPU。输入上限为 64 MiB、9600 万像素。生成器按 EXIF 方向旋转图片，读取 35 mm 等效焦距或采用上游的近似值，缺失焦距时使用 30 mm。焦距标定误差会影响预测场景的公制尺度。

新建或空的输出目录将得到完整 `scene.ply`、紧凑 `scene.splat` 和 `scene.json`。默认紧凑预算为 180,000 个高斯，可以用 `--max-splats` 调整。在超出预算的图层中，适配器按模型的两层图像网格分区取样，并按网格间距扩大两个最大主轴的标准差以保持覆盖。完整 PLY 保留上游的全部预测点、内参、外参及色彩空间标记。

`--input - --output -` 用标准输入传入一张照片，标准输出依次为 4 字节 `PPS1`、4 字节小端无符号 JSON 长度、UTF-8 JSON 和紧凑点数据。该模式在内存中处理照片和结果，返回值非零表示生成失败。

## 点格式和相机

每个记录固定 32 字节，均为小端序。空间坐标沿用 SHARP 的 OpenCV 相机约定，原点在原图相机中心，单位为米，X 向右、Y 向下、Z 向前。在 OpenGL/WebXR 中可将坐标、椭球一同绕 X 轴旋转 180°。原图像素位置满足 `u = fx*x/z + cx` 和 `v = fy*y/z + cy`。

| 字节偏移 | 存储值 | 解释 |
| --- | --- | --- |
| 0 | 3 × float32 | 中心 x、y、z |
| 12 | 3 × float32 | 沿局部主轴的标准差，米 |
| 24 | 4 × uint8 | sRGB 红、绿、蓝和非预乘 alpha |
| 28 | 4 × uint8 | 四元数 w、x、y、z。解码每分量 `(byte - 128) / 128` 后归一化 |

`scene.json` 中 `sourceSha256` 是输入原始字节的 SHA-256。`camera` 包含旋正后的 `width`、`height` 以及像素内参 `fx`、`fy`、`cx`、`cy`。`sourceCount` 为原模型点数，`count` 为实际导出的紧凑点数。`bounds.min`、`bounds.max` 和 `depth.p05`、`p50`、`p95` 根据紧凑场景的高斯中心计算。

## 验证

下列测试仅构造已知位置、颜色和旋转的人工高斯，调用上游 PLY 写入器，核对文件字段、紧凑二进制、相机内参、两层采样和 EXIF 旋转。测试无需权重。

```sh
runtime=${PICO_SHARP_HOME:-${XDG_CACHE_HOME:-$HOME/.cache}/pico-photo-portal/sharp}
MPLCONFIGDIR="$runtime/matplotlib" "$runtime/venv/bin/python" -IB -m unittest discover \
  -s reconstruction/sharp/tests -p 'test_*.py'
```
