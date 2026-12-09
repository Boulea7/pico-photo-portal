# 拾景 · Photo Portal

[简体中文](README.md) · [繁體中文](README.zh-Hant.md) · [日本語](README.ja.md) · **English**

[![Naiwa (奶蛙) leans back laughing with both hands on its belly. The phone at left still shows the original photo.](docs/media/naiwa-laugh-preview.jpg)](docs/media/naiwa-laugh-demo.mp4?raw=1)

On PICO Space Pro, pinch a scene out of a photo and place it in your room. The app rendered this preview offscreen with a simulated room, phone and hands. Naiwa is one of seven gallery samples. [16-second Naiwa demo (MP4)](docs/media/naiwa-laugh-demo.mp4?raw=1) · [Headset test status](docs/verification.md#pico-space-pro-真机) · [Artwork credit](THIRD_PARTY.md#奶蛙大笑演示) (in Chinese)

## Pick up a photo from a screen

Open a photo in your phone’s gallery or on a monitor. Install the [APK](https://github.com/Boulea7/pico-photo-portal/releases/latest/download/PhotoPortal.apk) on PICO, select **拾取眼前照片** and allow camera access. In the immersive view, pinch near the photo’s edge, then release and pinch again to confirm. If **窗口取景** opens, select **两秒后取景** (capture in two seconds), face the photo and confirm the crop. [Steps for both modes](docs/demo.md#拾取眼前照片)
The headset reconstructs the confirmed image offline. Glare and obscured edges affect clarity. On B3110, v0.1.2 opened the shared-window camera preview from the home screen with camera access allowed during use. A separate diagnostic confirmed a 768 × 768 color image from that camera path. After sender selection on the home screen and approval in the browser, the headset received a public sample and entered MR. Wearer tests are still pending for cropping a personal phone photo, aligning the three physical frame markers, bare-hand placement and sideways movement.

## Send the original photo

1. Connect the Mac, phone and headset to the same Wi-Fi with device-to-device access. On the Mac, run `npm start` at the repository root with Node.js 22 or later. On the phone, open and bookmark the full `/nearby/` URL printed in the terminal. Pick a photo and keep the page open.
2. In **从手机发送原图** (Send an original), tap **连接手机** (Connect phone). Under **选择手机**, pick the name shown in the browser. Tap **允许并发送这张照片** (Allow and send) on the phone. Once received, select **对齐并拾取** (Align and pick up) on PICO. Pinch frame markers 1 (top left), 2 (top right) and 3 (bottom right). Use **换一张并发送** for the next photo.

You can also send one photo to a Mac via AirDrop or compatible Quick Share, then [forward it from Finder](macos/send-selected-photo.command). Select **Mac 选图…** on PICO and approve on the Mac. Other options are an installed companion, [LocalSend link sharing](docs/research/localsend.md), and the pairing or QR code under **更多 → 其他连接方式** (More → Other connection methods).

[Desktop preview](http://127.0.0.1:8787/) · [One-minute demo guide](docs/demo.md) · [Project documentation](docs/README.md) · [Photo transfer options and tests](docs/research/README.md) · [Contributing](CONTRIBUTING.md) (in Chinese)
