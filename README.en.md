# 拾景 · Photo Portal

[简体中文](README.md) · [繁體中文](README.zh-Hant.md) · **English** · [日本語](README.ja.md) · [Русский](README.ru.md)

On PICO Space Pro, pinch a scene out of a photo and place it in your room. The app rendered this preview offscreen with a simulated room, phone and hands. Naiwa is one of seven gallery samples.

[![Naiwa (奶蛙) leans back laughing with both hands on its belly. The phone at left still shows the original photo.](docs/media/naiwa-laugh-preview.jpg)](docs/media/naiwa-laugh-demo.mp4?raw=1)

[16-second Naiwa demo (MP4)](docs/media/naiwa-laugh-demo.mp4?raw=1) · [Headset test status](docs/verification.md#pico-space-pro-真机) · [Artwork credit](THIRD_PARTY.md#奶蛙大笑演示) (in Chinese)

## Try a sample without a headset

With Node.js 22 or later, run `npm start` from the repository root. Open the [viewer](http://127.0.0.1:8787/) on that computer and select **重演样片** (Replay sample). The scenes are precomputed. To process your own photos on the computer, [set up local reconstruction](depth_scene/README.md) first.

## Pick up a photo from a screen

Open a photo full-screen in your phone’s built-in gallery or on a monitor. Capture works offline without installing anything on the phone. Install the [APK](https://github.com/Boulea7/pico-photo-portal/releases/latest/download/PhotoPortal.apk) on PICO, select **拾取眼前照片** and allow camera access. In the immersive view, pinch near the photo’s edge, then release and pinch again to confirm. If **窗口取景** opens, select **两秒后取景** (capture in two seconds), face the photo and confirm the crop. [Steps for both modes](docs/demo.md#拾取眼前照片)

The headset reconstructs the confirmed image offline. Glare and obscured edges affect clarity.

## Send a photo from a phone browser

1. Connect the Mac, phone and headset to the same Wi-Fi with device-to-device access. On the Mac, run `npm start` at the repository root with Node.js 22 or later. Find the `/nearby/` URL in the terminal or under **连接手机 → 手机上打开拾景网页** (Connect phone → Open phone webpage) on PICO. Open and bookmark it on the phone, pick a photo and keep the page open.
2. On the headset’s home screen, tap the device name shown in the phone’s browser. You can also select it from the **连接手机** list. Tap **允许并发送这张照片** (Allow and send) on the phone. Once received, select **对齐并拾取** (Align and pick up) on PICO. Pinch frame markers 1 (top left), 2 (top right) and 3 (bottom right). Use **换一张并发送** for the next photo.

Check for a thumbnail on PICO and a numbered frame on the phone. The browser preserves the composition but may strip metadata or convert the image to JPEG with a maximum long edge of 3,072 pixels. [Image processing](web/phone/photos.js)

You can also send one photo to a Mac via AirDrop or compatible Quick Share, then [forward it from Finder](macos/send-selected-photo.command). Select **Mac 选图…** on PICO and approve on the Mac. Other options are an installed companion, [LocalSend link sharing](docs/research/localsend.md), and the pairing or QR code under **更多 → 其他连接方式** (More → Other connection methods).

## What the headset tests covered

On B3110, v0.1.2 opened the shared-window preview from the home screen with while-in-use camera permission. A separate diagnostic confirmed a 768 × 768 color image. After sender selection on the home screen and browser approval, the headset received a public sample and entered MR. The v0.1.3 headset recording shows **进入空间** (Enter space) hiding the gallery and revealing the waterfall sample and pickup prompt above a real keyboard, with gallery controls working again on return. Cropping a personal phone photo, three-point alignment on the physical frame, bare-hand placement and sideways movement still await wearer testing.

[One-minute demo guide](docs/demo.md) · [Project documentation](docs/README.md) · [Photo transfer options and tests](docs/research/README.md) · [Contributing](CONTRIBUTING.md) (in Chinese)
