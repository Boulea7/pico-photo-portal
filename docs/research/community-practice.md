# 手机选图到头显的中文实操记录

2026-12-10 核对。视频时间点取自公开播放器画面。下列操作由各作者演示，本次未在手机或头显上复测。

## 头显里实际出现了什么

| 来源 | 可以在画面里复查的动作 | 对拾景的意义 |
| --- | --- | --- |
| 辉辉剑神，2026-11-20，用户给的 Vision Pro 原片 | 第一集 00:02.5，手机边出现捏起的小块图像；00:07 是瀑布；00:55 是有汽车和路灯的雪街。第二集显示格鲁吉亚山道。作者在简介写明 AirDrop 和 ML-SHARP。[原片第一集](https://www.bilibili.com/video/BV1G2ypzjE7Q/) · [第二集](https://www.bilibili.com/video/BV1G2ypzjE7Q/?p=2) | 片中可见的抓取、展开和走动观察可以逐项对照。手机端何时交付原图、生成耗时及首次配对均未出镜。 |
| VR松花酿酒春水煎茶，2026-12-07，自述为 PICO Space Pro | 另一条 14 秒投稿。00:00 手机显示橙色天际下的雪景，00:00.7 浅色窗帘前浮出雪地，00:01.25 出现三张长椅，00:02.3 远处的楼房和天空展开。[B 站原投稿](https://www.bilibili.com/video/BV1DfC3zCEYP/) | 照片前景先出现，背景随后补齐，房间在画面周边仍可见。无软件名、连接页或传输状态，设备型号来自作者说明。 |
| 南影炎，2025-03-21，PICO 4 Ultra 5.13.0.U 和 iPhone | 00:12 进 PICO 手机 App「我的」，00:16 点已连接设备的「导入相册」，00:23 手机选图，00:28–32 可见 JPG、HEIC 传输队列。00:42 头显文件列表能看到相同缩略图，00:52 相册显示这批照片，01:05 展示花朵的空间效果。[手机端 00:12](https://www.bilibili.com/video/BV12SXrYNEzw/?t=12) · [头显端 00:42](https://www.bilibili.com/video/BV12SXrYNEzw/?t=42) | 本次导入没有扫码。视频从已连接的设备开始，操作者手里有控制器，头显端还打开了文件和相册。Space Pro 上的同名入口与第三方自动收图能力仍需单独核实。 |
| 赤峰飞人乔尔特，2024-01-14，LocalSend | 03:05，电脑已发现附近手机；07:00，头显内显示 LocalSend 设置；08:00，头显有接收进度；09:27，系统文件页能看到收下的安装包。示例传的是 APK。另一篇图文在 Redmi 投影仪上展示了手机选文件、点设备名、接收端点接受的完整流程。[B 站头显接收 08:00](https://www.bilibili.com/video/BV1Yg4y1S7KQ/?t=480) · [少数派，2025-01-17](https://sspai.com/post/95529) | 两端安装并运行客户端后可按设备名投递。把收到的图直接显示在拾景里，才能省去头显端再找下载文件的动作。 |

PICO 4 系列手机应用的镜像说明描述了录制手机画面、传输帧的流程。PICO 商店里的第三方应用「再度光年」提供手机上传图片、自动同步到 VR 资料库的功能，支持列表包含 Space Pro，商店版本更新日为 2025-09-18。商店页没有交代两种手机的入口、首配方法、传输路线或其他应用的读取权限。[PICO 4 系列手机应用](https://play.google.com/store/apps/details?id=com.picovr.assistantphone.global&hl=zh) · [再度光年商店页](https://store.picoxr.com/cn/detail/1/7533525830631358464)

## 首次授权和下次选图

| 可复查的案例 | 用户要做什么 | 可以借用的设计 |
| --- | --- | --- |
| 华为隔空传送。科技小辛 2024-11-27 实拍，结合华为操作手册 | 双方兼容设备开启该功能且亮屏解锁。发送方打开单张照片，等掌形图标出现才握拳；接收端出现握拳图标才张掌。不同账号首次两边确认，双方都选信任才会在一小时内免重复确认。[B 站实拍](https://www.bilibili.com/video/BV1YZBQYzEnM/) · [手势说明](https://consumer.huawei.com/cn/support/content/zh-cn16046165/) · [首次和再次确认](https://consumer.huawei.com/cn/support/content/zh-cn16070677/) | 头显明确显示「这张图已就绪」再接受捏合；一次接收和一段时间内信任分开。此例依赖鸿蒙系统的图库与手势集成。 |
| PairDrop。公开项目及 iOS 快捷指令，2026-12-10 核对 | 同网双方打开同一网页，点对方设备并选文件，日常可用书签，无需从头显扫码。若想直接从手机相册发，iOS 先添加作者的快捷指令，Android 则需先安装网页应用（PWA）以注册为系统分享目标。项目另支持数字码或二维码配对。[项目说明](https://github.com/schlagmichdoch/PairDrop) · [两种手机的分享入口](https://github.com/schlagmichdoch/PairDrop/blob/master/docs/how-to.md) | 临时访客点短网址选图。经常使用的人才需要建立固定的相册分享入口。两个入口都让用户明确交付选中的文件。 |
| Blip。少数派多设备实用记录，2025-12-09 | 作者先在各端安装客户端并用同一邮箱登录，给自己的设备取可辨识名称。iOS 版支持在系统分享菜单内发送；V2EX 用户也报告了 iPhone 首次批量接收后找不到默认目录的情况。[少数派作者记录](https://sspai.com/post/104427) · [iOS 商店说明](https://apps.apple.com/cn/app/blip-send-files-in-a-click/id6463305181) · [V2EX 用户反馈](https://www.v2ex.com/t/1229727) | 记住用户认可的接收设备，发送结束时在头显回显同一张缩略图。单独一个「发送完成」提示不足以说明已能抓取。 |

少数派作者也用快捷指令将相册或文件中的图片送上 Quote/0 墨水屏。2025-08-13 的记录保留了配置和屏上结果，首次需先关联设备、配置接口；此后可在手机选图，接收屏无需参与每次选图。可借用的是固定接收端的方式。[少数派作者实操](https://sspai.com/post/101805)

**空间影像与全景。** LoadingVR 于 2025-02-12 演示的 Quest 应用 Photon 支持登录网页、上传空间视频和把平面视频转成 3D。另一个同名开源文件传输项目要求两端运行 Photon，README 仍把 iOS 列为待支持。国内炫云灵境 2025-08-13 的全景教程让用户在 PICO 端登录账号或输入作品访问码。Apple 的空间照片可经同一 Apple 账户与 iCloud 照片自动同步，头显仍需知道用户要展示哪张。[Quest Photon 作者演示](https://www.bilibili.com/video/BV14MNkeKERV/) · [文件传输 Photon](https://github.com/abhi16180/photon) · [炫云全景官方教程](https://vr.shinewonder.com/pano-news/web/details.html?id=1&type=news) · [Apple 空间照片说明](https://support.apple.com/zh-cn/guide/iphone/iph6e3a6d4fe/ios)

对拾景，普通手机用系统选图或「分享 → 拾景」明确交付这一张，头显收到后显示同一缩略图，再接受捏合、抬手和松手。配对做过一次，后续换图应能复用，手机无需对着戴在脸上的头显扫码。小红书、酷安这轮未找到可公开复查且足以证明第三方读取手机当前照片的原帖。
