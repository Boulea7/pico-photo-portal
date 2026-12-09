# 拾景 iPhone 伴侣

拾景支持 iOS 16 及以上版本。iPhone 和 PICO 连到允许设备互访的同一 Wi-Fi 后，可以在头显里直接选择手机，也可以继续使用二维码或八位配对码。

## 从 iPhone 选照片

1. 打开 iPhone 上的「拾景」，首次使用时允许访问「本地网络」。点「从相册选照片」，用系统选择器选一张。照片会先显示在手机上。
2. 在 PICO 的「附近手机」中选择 iPhone 屏幕上写的名称。手机弹出头显名称和局域网地址，点「连接并发送这张照片」。也可以先在头显选手机，手机点「连接并选照片」后会直接打开系统相册选择器。
3. 保持拾景在前台，看到「PICO 已收到照片」后点「查看照片」。横放手机，按头显提示依次对准相框的 **1 左上、2 右上、3 右下**。换横图或竖图时，相框大小保持一致，原图等比居中。用「换一张照片」更新头显，用「退出查看」返回选图页，「结束连接」解除配对。
4. 从系统「照片」投送时，打开一张照片，点分享 →「拾景」。首次可在分享应用的「更多」中找到它。通过附近发现连接时，扩展会暂存这张照片，点「完成」后回到拾景，头显取图并确认。尚未配对时，先打开拾景完成第 2 步，再回「照片」分享当前图片。在系统「照片」里翻到另一张后，对新照片再点一次分享即可换片。

附近连接由头显主动取图，适用于允许 PICO 访问手机、手机无法访问头显服务端口的 Wi-Fi。手机只向本次确认的同一局域网地址和持有本次凭据的头显提供所选照片。切到后台或锁屏会暂停服务，回到前台可继续本场连接。默认授权有效期为 30 分钟。「连接设置」可以改广播名称、关闭附近发现或解除配对。普通签名的 iOS App 通常只能读到通用名称 `iPhone`，拾景会补上短编号，手机和头显会显示相同的名称。[Apple 设备名称说明](https://developer.apple.com/documentation/uikit/uidevice/name)

下面是 iPhone 17 Pro 模拟器实拍的查看页，画面使用项目公开样片「瀑布落日」。

![iPhone 横屏查看瀑布照片，固定相框的三个编号角与上下工具栏](Tests/Evidence/iphone-fixed-photo-frame.jpg)

## 用二维码或八位码连接

在头显或电脑观看页打开配对页。iPhone 在「连接设置」中选择「扫描头显二维码」或粘贴链接，也可展开「使用八位配对码」，查找中继或填入局域网地址，再输入短码。该方式会从手机向头显或中继发送图片，系统分享扩展收到回执后直接返回「照片」。用系统相机扫描实体屏幕上的二维码，也能打开免安装的网页发送端。

## 安装到自己的 iPhone

目前仓库提供 Xcode 工程。用 Mac 打开 [PhotoPortal.xcodeproj](PhotoPortal.xcodeproj)，在 Xcode 登录 Apple 账号，为 `PhotoPortal` 和 `PhotoPortalShare` 选择同一个 Team 并启用自动签名。若标识已被占用，在项目 Build Settings 中将 `PORTAL_BUNDLE_ID` 改为自己的唯一标识。两个目标共用的 Keychain Sharing 和 App Groups 标识均会随之更新。连接并信任 iPhone，在手机「设置 → 隐私与安全性」开启开发者模式，按系统提示确认。最后在 Xcode 选中自己的 iPhone，运行 `PhotoPortal` scheme。[Apple 开发者模式说明](https://developer.apple.com/documentation/xcode/enabling-developer-mode-on-a-device) · [Apple 的 iOS 能力表](https://developer.apple.com/help/account/reference/supported-capabilities-ios/)

系统相册选择器只交付明确选中的照片。配对凭据保存在本机解锁后可用的共享钥匙串。附近连接的待取照片保存在受数据保护的共享容器内，换片时覆盖，解除配对时清除。App 在用户允许后才会处理头显请求。与清单 SHA-256 匹配的样片按原字节传输，其他选片在手机上校正方向，移除原始 EXIF/GPS 并转换成最长边不超过 3072 像素的 JPEG。iPhone 从配对目标获取样片清单，安装包内没有预置照片。[Apple 相册选择器说明](https://developer.apple.com/documentation/photokit/selecting-photos-and-videos-in-ios) · [Apple 本地网络权限说明](https://developer.apple.com/documentation/technotes/tn3179-understanding-local-network-privacy)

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

检查会启动只监听本机随机端口的临时中继。它覆盖附近邀请的来源校验、取图请求解析、二维码和八位码配对、原始字节匹配、系统文件和数据附件、HEIC 转换、元数据清理、上传状态和照片读回。

2026-12-10 在 iPhone 17 Pro、iOS 27.2 模拟器的回环网络上验证了附近发现和主动取图。测试头显通过 Bonjour 找到手机。系统选图器先后选中格鲁吉亚和瀑布，系统「照片」分享扩展再选格鲁吉亚。接收器三次写入实际拾景中继，再逐字节对照原始 JPEG。模拟手机无法访问头显端口时，手机对该入口发出 0 次请求。来源不匹配、拒绝、无选图、过期回执、未换片、后台暂停、前台恢复、关闭发现和解除配对均已覆盖。查看页也实测了从横向「瀑布落日」换成竖向「奶蛙端上热饭」，三枚标记的中心坐标逐个相同，上下工具栏保持可点。另用仓库的 Android 头显 Java 客户端连接同一 iOS 模拟器，验证了邀请、原图取回、接收端回读、回执和头显主动断开后的授权撤销。模拟器不能验证实体 iPhone 的本地网络授权弹窗、签名安装及无线网络环境。

2026-12-09 也在独立的 iPhone 17 Pro、iOS 27.2 模拟器上实测了原生界面。真实系统相册选择器选中项目的格鲁吉亚样片，局域网中继收到完全相同的 JPEG 并进入就位状态。系统「照片」分享菜单随后通过共享钥匙串使用同一配对，成功发送另一张照片。横屏原图显示和投送回执均已留存。物理 iPhone、实体相机扫码及真机局域网权限弹窗仍待实测。

同一台 iPhone 模拟器还把一张 848×566 的非预置 PNG 从系统相册送到 Android 15 接收模拟器中的发布版 APK。接收器获得 156,272 字节 JPEG，与独立计算的预期文件逐字节一致。照片先进入就位状态，随后 APK 在本地用 MiDaS 完成重建，产出 119,992 个高斯。

这次跨平台测试让 iPhone 的 URLSession 连接 Mac 回环端口，测试脚本经 ADB 管道把 TCP 字节交给另一台 Android 模拟器的 `nc`，再经虚拟 WLAN 到达接收 APK 的 DirectHost。这条测试链路保留 HTTP 头部和图片字节。实体设备同 Wi-Fi 直连的网络条件仍需在真机核对。
