# 从系统相册投送一张照片

手机负责把正在看的这一张交给 Mac。Mac 只打开你明确选中的文件，再通过局域网把它交给你批准的头显。Mac 需要 Node.js 22 或更新版本，头显安装本项目的新版 APK。

1. 在 iPhone「照片」打开一张图，点「分享」→「隔空投送」，选择 Mac。同一 Apple 账户的设备可自动接受，其他情况按 Mac 提示操作。macOS 可能把照片存入「下载」，也可能让你选择在「照片」中打开。若已进入「照片」，只导出刚收到的那一张。[Apple 隔空投送说明](https://support.apple.com/guide/mac-help/mh35868/mac)
2. 在 Mac 双击[投送所选照片](send-selected-photo.command)，在系统选择框点刚收到的文件。也可以在终端运行下面的命令，并从 Finder 把该文件拖入终端以填写路径。
3. 在头显打开「连接手机」，选择这个 Mac 显示的「Mac 选图」名称。Mac 会列出请求的头显和所选文件名，点「允许」。收到头显回执后，终端显示「头显已确认收到这张照片」。

```sh
macos/send-selected-photo.command -- "/path/to/one-photo.heic"
```

手机无需安装拾景、添加快捷指令或收藏网址。Mac 与头显需在可互访、支持 Bonjour 的局域网上。Mac 有多个物理网口时，可以在文件参数前加 `--interface en0` 指定实际网口。拒绝、超时或断开后可重新运行并选择同一文件。原文件保留在原位置。

## 直接从 Finder 拖入

经常使用时，可以把以下命令运行一次。这会在所选目录的新子文件夹里生成「投送这一张.app」。把 Finder 中收到的单个文件拖到这个图标上，即可省去 Mac 的选图框。它引用当前项目的位置，移动项目后可以重新生成。双击应用也能打开单文件选择器。[Apple 对可接收 Finder 拖入文件的应用说明](https://developer.apple.com/library/archive/documentation/LanguagesUtilities/Conceptual/MacAutomationScriptingGuide/ProcessDroppedFilesandFolders.html)

```sh
macos/send-selected-photo.command --make-finder-app "$HOME/Desktop"
```

Mac 会在内存中核对是否为内置样片。内置样片保留原始字节，便于头显匹配已生成的场景。其他照片用 macOS ImageIO 处理方向，最长边限制为 3072 像素，并用新图像写出，省去原来的拍摄位置等元数据。输入文件上限为 64 MiB、6400 万像素，发送内容上限为 12 MiB。临时副本在操作结束后清理。

## Android、快捷指令与网页收藏

支持与 AirDrop 互传的 Android 设备也能从系统相册点「分享」→「Quick Share」→ Mac。Google 的操作说明要求 Mac 临时对所有人可见并接受通知，用户可自行决定是否使用。对于其他 Android 机型，Google 的跨平台二维码会把文件端到端加密上传到 Google 服务器并保留最多 24 小时，需要互联网。[Google 的两种跨平台传输方式](https://support.google.com/android/answer/9286773?hl=en)

iPhone 的系统分享可以把当前选图作为「图像」交给自行添加的快捷指令。「获取 URL 内容」支持用文件作 POST 请求体。拾景的 `/nearby/` 是可收藏的手机网页。使用网页发送时，在手机上选图，并在手机上确认具名头显的邀请。macOS 的 `shortcuts` 命令提供运行、列出、查看和签名。用 Apple 的公开 iCloud 链接分发快捷指令需先由发布者实际共享。上面的 Finder 入口只依赖本机脚本。[Apple 的快捷指令输入类型](https://support.apple.com/guide/shortcuts/input-types-apd7644168e1/ios) · [以文件为请求体](https://support.apple.com/guide/shortcuts/apd58d46713f/ios) · [快捷指令的命令行和签名](https://support.apple.com/guide/shortcuts-mac/apd455c82f02/mac)

## 验证范围

2026-12-10 的本机回环验收从可执行的 `.command` 和一个带空格的相对文件路径开始。测试将网卡限制在回环，核对真实 Bonjour 注册，并在请求方和文件名匹配后代为输入同意或拒绝。生产 Android `NearbyPhonePull` 和 `DirectServer` 收到 533,720 字节的瀑布样片，以及从 HEIC 转出的 1,537 字节 JPEG。两张图的 SHA-256 均匹配，头显确认后立即断开，Mac 仍正确显示已收到。拒绝时返回 403，接收端没有读取照片。Finder 投送应用也已本地编译并核对单文件拖入处理程序。实体手机对 Mac 的系统投送、Finder 手动拖入和头显佩戴体验，需在相应设备上确认。

```sh
node --test macos/send-selected-photo.test.mjs
```
