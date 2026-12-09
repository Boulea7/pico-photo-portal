# 拾景 iPhone 伴侣

在 iOS 16 及以上版本，可以从系统「照片」的分享菜单，把当前这张照片投到头显。安装拾景后先配对一次，同一场演示里可以连续换照片。

## 配对和投送

1. iPhone 与 PICO 连到同一个允许设备互访的 Wi-Fi。在头显打开「手机直连」，或在电脑的拾景观看页打开「配对手机」。
2. 在 iPhone 的拾景里点「配对头显」→「扫描头显二维码」，将手机相机对准显示二维码的实体显示器，或已在实体屏幕上投出的头显画面。佩戴头显时，可在手机上展开「使用八位配对码」，通过「查找附近的中继」选择支持 Bonjour 的中继，或手动填写局域网地址，再输入头显里的短码。也可点粘贴按钮导入完整配对链接。
3. 在系统「照片」中打开一张照片，点分享 →「拾景」。首次使用时可以从分享应用列表的「更多」找到它。选中扩展后会自动投送，收到中继确认后返回「照片」。
4. 也可在拾景里点「从相册选择」或选一张样片。横放手机后，照片以整块屏幕为边界居中等比显示，常规照片两侧自然留黑。使用系统「照片」时可轻点隐藏工具栏，再校准手机位置。轻点照片显示控制项。头显拿起和放置景物后，手机仍保留原图。拾景显示照片时会保持前台亮屏。

用系统相机扫描实体屏幕上的同一二维码，会在 Safari 打开手机投送页。这个入口可直接演示，无需安装、签名或开发者账号。原生分享扩展通过 Wi-Fi 上的拾景会话传输。

## 安装到自己的 iPhone

打开 [PhotoPortal.xcodeproj](PhotoPortal.xcodeproj)。在 Xcode 为 `PhotoPortal` 与 `PhotoPortalShare` 同时选择自己的 Team，启用自动签名。若默认 App ID 已被使用，在项目 Build Settings 中把 `PORTAL_BUNDLE_ID` 改为自己的唯一标识，两个目标及共享钥匙串会随之更新。选择已配对并开启开发者模式的 iPhone，运行 `PhotoPortal` scheme。免费 Apple 开发者账户支持 Keychain Sharing。[Apple 的 iOS 能力表](https://developer.apple.com/help/account/reference/supported-capabilities-ios/)

系统相册选择器只交付用户选中的照片。相机权限用于扫描二维码，局域网权限用于发现或访问中继。配对凭据存放在本设备解锁后可用的共享钥匙串，选「解除配对」即可清除。官方样片按清单的 SHA-256 匹配原始字节，其他选片在手机上校正方向、移除原始 EXIF/GPS 并转换成最长边不超过 3072 像素的 JPEG。[Apple 相册选择器说明](https://developer.apple.com/documentation/photokit/selecting-photos-and-videos-in-ios) · [Apple 共享钥匙串说明](https://developer.apple.com/documentation/security/sharing-access-to-keychain-items-among-a-collection-of-apps)

## 验证

从仓库根目录运行以下命令可用 iOS Simulator SDK 构建 App 和内嵌分享扩展。

```sh
xcodebuild -project ios/PhotoPortal.xcodeproj -scheme PhotoPortal \
  -destination 'generic/platform=iOS Simulator' CODE_SIGNING_ALLOWED=NO build
```

在装有 Xcode 和 Node.js 22 或更新版本的 Mac 上运行宿主集成检查。

```sh
./ios/check.sh
```

检查会启动只监听本机随机端口的临时中继，并创建一场独立测试会话。它使用生成的照片和仓库样片核对两种配对方式、原始字节匹配、系统文件和数据附件、HEIC 转换、元数据清理、上传状态和照片读回。
2026-12-09 也在独立的 iPhone 17 Pro、iOS 27.2 模拟器上实测了原生界面。真实系统相册选择器选中项目的格鲁吉亚样片，局域网中继收到完全相同的 JPEG 并进入就位状态。系统「照片」分享菜单随后通过共享钥匙串使用同一配对，成功发送另一张照片。横屏原图显示和投送回执均已留存。物理 iPhone、实体相机扫码及真机局域网权限弹窗仍待实测。

同一台 iPhone 模拟器还把一张 848×566 的非预置 PNG 从系统相册送到 Android 15 接收模拟器中的发布版 APK。接收器获得 156,272 字节 JPEG，与独立计算的预期文件逐字节一致。照片先进入就位状态，随后 APK 在本地用 MiDaS 完成重建，产出 119,992 个高斯。

这次跨平台测试让 iPhone 的 URLSession 连接 Mac 回环端口，测试脚本经 ADB 管道把 TCP 字节交给另一台 Android 模拟器的 `nc`，再经虚拟 WLAN 到达接收 APK 的 DirectHost。这条测试链路保留 HTTP 头部和图片字节。实体设备同 Wi-Fi 直连的网络条件仍需在真机核对。
