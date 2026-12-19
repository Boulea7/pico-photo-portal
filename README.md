# 拾景 · Photo Portal

**简体中文** · [繁體中文](README.zh-Hant.md) · [English](README.en.md) · [日本語](README.ja.md) · [Русский](README.ru.md)

在 PICO Space Pro 上捏起照片，松手侧移可见视差。演示由拾景离屏渲染，房间、手机和手势均为模拟。图库内置 7 张样片。

[![奶蛙（奶娃）仰头捧腹大笑，左侧手机仍显示原图](docs/media/naiwa-laugh-preview.jpg)](docs/media/naiwa-laugh-demo.mp4?raw=1)

[奶蛙大笑演示（16 秒，MP4）](docs/media/naiwa-laugh-demo.mp4?raw=1) · [真机验证进度](docs/verification.md#pico-space-pro-真机) · [奶蛙素材来源](THIRD_PARTY.md#奶蛙大笑演示)

## 只有电脑时

在仓库根目录用 Node.js 22+ 运行 `npm start`，在同一台电脑打开[观看页](http://127.0.0.1:8787/)，点「重演样片」。内置场景已预先生成。电脑处理自选照片需先[配置本地重建环境](depth_scene/README.md)。

## 拾取眼前照片

在 PICO 安装 [APK](https://github.com/Boulea7/pico-photo-portal/releases/latest/download/PhotoPortal.apk)，用手机自带相册或显示器全屏打开照片。取景可离线，手机无需安装应用。点头显的「拾取眼前照片」并允许使用相机。若显示「屏幕取景」，捏住照片边缘、松手再捏确认。若显示「窗口取景」，点「两秒后取景」，正对照片，再确认裁片。[两种取景步骤](docs/demo.md#拾取眼前照片)

头显在本机重建确认的画面，反光和边缘遮挡会影响清晰度。

## 从手机浏览器发送整张照片

1. Mac、手机、头显接入可互访的同一 Wi-Fi。Mac 在仓库根目录用 Node.js 22+ 运行 `npm start`。在终端或头显「连接手机 → 手机上打开拾景网页」查看 `/nearby/` 网址。用手机浏览器打开并收藏，选图后保持网页打开。
2. 在头显首页点手机网页显示的设备名，也可在「连接手机」列表点选。手机点「允许并发送这张照片」。收图后点「对齐并拾取」，按 1 左上、2 右上、3 右下捏手机相框。换图点「换一张并发送」。

核对头显缩略图和手机上的编号相框。网页保留完整构图，但可能去除元数据或转成最长边不超过 3,072 像素的 JPEG。[图片处理逻辑](web/phone/photos.js)

也可用隔空投送或兼容的 Quick Share 传一张图到 Mac，[从 Finder 投送](macos/send-selected-photo.command)，头显选「Mac 选图…」，在 Mac 确认。其余入口有已装伴侣直连、[LocalSend 链接分享](docs/research/localsend.md)，以及「更多 → 其他连接方式」底部的配对码或二维码。

## 真机验证范围

B3110 上的 0.1.2 获准在使用期间取景后，从首页打开了窗口相机预览，独立诊断确认画面为 768 × 768 彩色。首页点选发送端、浏览器同意后，头显收到公开样片并进入 MR。0.1.3 点「进入空间」后，录屏中实体键盘上方可见瀑布样片和拿取提示，图库窗口收起，返回后可继续操作。个人相册照片裁切、实体相框三点对齐、佩戴时裸手放置和侧移仍待验证。

[一分钟演示指南](docs/demo.md) · [项目文档](docs/README.md) · [照片投送路线研究](docs/research/README.md) · [贡献指南](CONTRIBUTING.md)
