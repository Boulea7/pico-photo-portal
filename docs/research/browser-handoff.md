# 手机浏览器怎样找到拾景并把照片送到 PICO

2026-12-10。手机可以用自带浏览器把选中的照片传给 Mac，再由 PICO 主动取回。两端都只向 Mac 建立连接，使用期间 Mac 需保持中继运行。同网桌面浏览器和实体 B3110 已跑通选图、邀请、确认收件和端侧重建。用户实体手机另一次选取个人照片后，头显未发现该手机，仍缺这张照片的收件回执。[实体设备验证](../verification.md#附近发现收件与重建)

## 默认入口 `/nearby/`，手机免安装、免输配对码

1. 让 Mac、手机和头显接入可互访的网络。Mac 已运行中继时沿用它的端口，本次现场为 `8791`。新部署可在仓库根目录运行 `npm start`，默认端口为 `8787`。用 `scutil --get LocalHostName` 核对 Mac 当前的 Bonjour 主机名。例如主机名是 `studio`、现场端口是 `8791` 时，在手机浏览器打开 `http://studio.local:8791/nearby/`，把它加到书签。Mac 遇到重名时可能在名称末尾加数字。[中继端口](../../server/index.mjs) · [Bonjour 广播](../../server/network.mjs) · [Apple 的本地主机名说明](https://support.apple.com/guide/mac-help/mchlp2322/mac)
2. 保持网页在前台，记住页面显示的手机名称。PICO 点「从手机发送原图 → 连接手机」，在「选择手机」点同名项。Mac 为这个标签发布 `_pp-phone._tcp`，也在固定中继端口的目录中提供该网页手机。头显可以沿中继端口邀请和取图。手机显示请求方，点「允许连接」。如果已经选好照片，按钮会显示「允许并发送这张照片」。[头显连接面板](../../android/app/src/main/kotlin/io/github/boulea7/photoportal/PhoneConnectionPanel.kt) · [网页手机目录](../../android/app/src/main/java/io/github/boulea7/photoportal/BrowserPhoneDirectory.java) · [逐标签发现、邀请与回执](../../server/nearby.mjs)
3. 也可以连接后再点「选择并发送照片」。系统选图后，手机将照片送至 Mac，头显主动取图并确认相应的照片版本，网页才显示「头显已接收」并打开带有三个编号角标的原图。此时在头显点「对齐并拾取」，依次捏合 1 左上、2 右上、3 右下。手机可换图，或点「停止共享」结束。[网页操作与回执](../../web/nearby/nearby.js)

**备用配对入口 `/phone/`。** 如果附近发现暂不可用，展开「其他连接方式 → 使用配对码连接」。在 PICO 打开「更多 → 其他连接方式」，选择「附近中继」中的 Mac，展开「配对码与二维码」读出八位码。在网页点击「连接头显」输入该码，再点「选择照片 → 从系统相册选取」。备用网页的「中继已收图」只说明中继已接收，后续可在头显标定相框并拿取照片。[头显配对界面](../../android/app/src/main/kotlin/io/github/boulea7/photoportal/ConnectionOptions.kt) · [备用网页](../../web/phone/app.js)

**想让第一次使用也免输地址，可以在桌面贴一枚预先写好的 NFC 标签。** NDEF 的 URI 记录只写固定的 `/nearby/` 入口，不写会话凭证。手机触碰并确认打开，然后按上面的步骤选图。iPhone XS 及以后的支持机型可在用机状态读标签并弹出通知。Android 16 把 HTTP(S) 标签交给能打开链接的应用，Android 17 增加打开链接的通知。需要支持 NFC 且已开启的手机。也可以由布置者预存书签，或把入口印在桌边供首次输入。以上方法都能让佩戴者继续戴着头显。[Apple 后台读标签](https://developer.apple.com/documentation/corenfc/adding-support-for-background-tag-reading) · [Android NFC 分发](https://developer.android.com/develop/connectivity/nfc/nfc)

## 发现中继、配对、传图各依赖什么

| 环节 | 手机浏览器能做什么 | 部署或产品要提供什么 |
| --- | --- | --- |
| 第一次找到 Mac | 打开已知 URL，由系统解析指定的 `.local` 名 | 入口至少要通过名字、书签或实体标签交给手机一次。Mac 发布 `_photoportal._tcp` 后，PICO 原生 `NsdManager` 可以枚举服务。通用网页枚举 Bonjour 服务的 W3C 草案已停止，Safari/Chrome 页面应使用已知入口。[Android 发现实现](../../android/app/src/main/java/io/github/boulea7/photoportal/RelayDiscovery.java) · [W3C 草案状态](https://www.w3.org/TR/discovery-api/) |
| 备用八位码 | `/phone/` 将短码提交到同源中继 | 备用八位码默认随 30 分钟会话过期，在有效期内可多次兑换同一发送端凭证。要提供真正的一次性邀请，需让中继在成功兑换时原子消费短码，设置短有效期，并允许头显撤销或换码。短码本身不能定位未知 Mac。[会话实现](../../server/session.mjs) |
| 接收照片 | 从系统选择器读取用户选中的文件，同源 HTTP 上传 | 默认入口由 PICO 定期向 Mac 查询照片并回执。备用码入口使用事件长轮询和下载。Mac 持有照片内容。一次成功的 TCP 连接和照片读回，才能确认该方向的传输。相同 Wi-Fi 名称无法保证可达性，访客隔离可能同时影响组播发现和 TCP。[头显连接与下载](../../android/app/src/main/java/io/github/boulea7/photoportal/RelayApi.java) · [网页文件输入](https://developer.mozilla.org/en-US/docs/Web/HTML/Reference/Elements/input/file) |

默认的「头显点名」需要手机先打开 `/nearby/`。每个已打开的标签有独立的名称、邀请和传图授权，用户在手机确认后头显才可取图。初次知道 Mac 入口、头显与 Mac 能互通，是免输码流程的两个独立前提。

## 局域网、Safari 和 HTTPS

- `.local` 名称通常在当前链路用 mDNS 解析，跨 VLAN、访客隔离、组播过滤或 VPN 都可能改变结果。Android 系统 DNS 解析器自 2021 年 11 月起支持 `.local`，官方明确排除 VPN 和移动数据连接。即便发现被挡，只要双方到 Mac 的 TCP 仍通，也可把**已有稳定局域网地址**写在实体标签或书签里，使用者仍然免输 IP。部署普通内部 DNS 别名时还要核对拾景的 Host 校验，当前实现接受 `.local` 名、合格的本机地址等指定形式。[RFC 6762](https://datatracker.ietf.org/doc/html/rfc6762#section-3) · [Android DNS 解析器](https://source.android.com/docs/core/ota/modular-system/dns-resolver) · [拾景 Host 校验](../../server/network.mjs)
- iPhone 上直接在 Safari 打开本地页面与原生 App 使用 Bonjour 的授权规则不同。Apple 的 TN3179 将 Safari、WKWebView 和 SFSafariViewController 发起的流量列为系统本地网络隐私检查的例外。Safari 可按用户设置对 HTTP 网站显示连接警告。Android 上从公网网页发请求到局域网还会涉及 Chrome 的 Local Network Access 机制。直接打开 Mac 页面并同源上传可省去公网入口和跨域环节。[Apple TN3179](https://developer.apple.com/documentation/technotes/tn3179-understanding-local-network-privacy) · [iPhone 的 HTTP 网站提示](https://support.apple.com/guide/iphone/get-http-website-warnings-iphfba2ed790/ios) · [Chrome 的局域网访问权限](https://developer.chrome.com/blog/local-network-access)
- 普通文件输入和同源上传可用于可信局域网 HTTP。HTTP 上照片和配对凭证以明文经过网络，需要传输保密性时应提供客户端信任且主机名匹配的 HTTPS。`navigator.share()` 向外调出系统分享菜单，需要安全上下文，拾景已将它做成可选操作。让系统相册主动把图片「分享给这个网站」另需支持 Web Share Target 的浏览器及已安装的 Web App。免安装流程从网页内的「从系统相册选取」开始。[拾景的能力检测](../../web/phone/photos.js) · [Web Share API](https://developer.mozilla.org/en-US/docs/Web/API/Navigator/share) · [Chrome 的接收分享说明](https://developer.chrome.com/docs/capabilities/web-apis/web-share-target)
- 从相册选已有照片只交给网页本次选中的文件。如果另做网页内摄像头扫码，调用 `getUserMedia()` 需要安全上下文和用户的相机授权。读固定书签或 NFC 标签可直接跳过摄像头环节。[文件选择器](https://developer.mozilla.org/en-US/docs/Web/API/File_API/Using_files_from_web_applications) · [网页摄像头权限](https://developer.mozilla.org/en-US/docs/Web/API/MediaDevices/getUserMedia)

## 三个开源方案可借鉴的部分

| 方案和许可 | 上游实际做法 | 对拾景的启示 |
| --- | --- | --- |
| PairDrop，GPL-3.0 | 两端先打开同一实例，服务端按观察到的 IP 等条件分组。六位码成功兑换后即删除，并向双方分发可用于后续相认的秘密。五字母码用于临时公共房间。一般用 WebRTC DataChannel 发文件，默认配置包含公共 STUN。自建可指定 ICE 配置和启用默认关闭的 WebSocket 后备。 | 可借鉴「展示名字 → 发起 → 同意」及一次性兑换语义。房间码解决同实例内相认，页面和信令仍要先可达。自建 WebSocket 后备的源码按对端是否报告支持 WebRTC 选路径，不能保证任意 ICE 建连失败都会切换。拾景的照片和场景本就由 Mac 处理，沿用 HTTP 可直接接入已有会话。[产品说明](https://github.com/schlagmichdoch/PairDrop/blob/7874a7a7fea0bcd951114a9ac02ce52899113e31/README.md#paired-devices-and-public-rooms--internet-transfer) · [兑换与删除](https://github.com/schlagmichdoch/PairDrop/blob/7874a7a7fea0bcd951114a9ac02ce52899113e31/server/ws-server.js#L185-L227) · [传输选择](https://github.com/schlagmichdoch/PairDrop/blob/7874a7a7fea0bcd951114a9ac02ce52899113e31/public/scripts/network.js#L1044-L1059) · [自建选项](https://github.com/schlagmichdoch/PairDrop/blob/7874a7a7fea0bcd951114a9ac02ce52899113e31/docs/host-your-own.md#websocket-fallback-for-vpn) · [许可证](https://github.com/schlagmichdoch/PairDrop/blob/7874a7a7fea0bcd951114a9ac02ce52899113e31/LICENSE) |
| Classic Snapdrop，GPL-3.0 | 打开同一实例的浏览器连接信令服务，服务端按 `peer.ip` 将在线客户端放进房间。前端建立 WebRTC 数据通道，源码配置公共 STUN。原项目说明已被 LimeWire 收购，经典代码仍可自托管。 | 可借鉴打开后点设备的界面。公开站点的现状与经典自建代码要分别核对。复制页面或打开公共站点都不会让手机自动找到实体 PICO。[经典仓库说明](https://github.com/SnapDrop/snapdrop/blob/b8b78cc22a672fd7c442f5a4866a8d9b0c05362e/README.md) · [房间逻辑](https://github.com/SnapDrop/snapdrop/blob/b8b78cc22a672fd7c442f5a4866a8d9b0c05362e/server/index.js#L81-L109) · [ICE 配置](https://github.com/SnapDrop/snapdrop/blob/b8b78cc22a672fd7c442f5a4866a8d9b0c05362e/client/scripts/network.js#L523-L528) · [许可证](https://github.com/SnapDrop/snapdrop/blob/b8b78cc22a672fd7c442f5a4866a8d9b0c05362e/LICENSE) |
| qrcp，MIT | `qrcp receive` 在电脑提供上传页，同时在终端输出普通 URL 与二维码。手机打开同一 URL 就能选文件。上游支持固定端口和指定 FQDN。 | 这是手机浏览器主动送到电脑的直接先例。拾景已有接收 API 和头显消费路径，可保留这种简短的用户流程。qrcp 本身将文件交给电脑目录，未接入拾景会话。[收件命令](https://github.com/claudiodangelis/qrcp/blob/3160f8b1026f8f1a2fb3203b3842c689b63607fe/cmd/receive.go#L14-L33) · [上传处理](https://github.com/claudiodangelis/qrcp/blob/3160f8b1026f8f1a2fb3203b3842c689b63607fe/server/server.go#L326-L345) · [许可](https://github.com/claudiodangelis/qrcp/blob/3160f8b1026f8f1a2fb3203b3842c689b63607fe/LICENSE) |

WebRTC 的信令需要应用另行提供。局域网可达的 ICE host candidate 有机会直连。网络策略或浏览器隐藏、过滤候选时，成功率需实测。STUN 可提供外部映射地址，TURN 可转发数据。若自托管 PairDrop 并要求所有请求留在局域网，还需替换默认公网 STUN，按需要提供本地中转。一个跨网案例里，双方输入同一房间码后仍未在界面相见，维护者将原因定位为缺少 TURN 时握手失败。现场 PICO TCP 8787 的结果只覆盖该入站端口。拾景使用 Mac HTTP 中继时，配对、选片和传图都可留在现有本地服务。[WebRTC 信令与 ICE](https://webrtc.org/getting-started/peer-connections) · [PairDrop 默认 ICE 配置](https://github.com/schlagmichdoch/PairDrop/blob/7874a7a7fea0bcd951114a9ac02ce52899113e31/server/index.js#L40-L51) · [PairDrop issue #497](https://github.com/schlagmichdoch/PairDrop/issues/497)

B 站 91 秒的 iPhone / Windows 演示在简介中逐步说明「两端先开网页、再点对方」。Snapdrop FAQ 收录了 TheiTeckHq 的操作视频。PairDrop 作者在 Reddit 讨论了配对、公网实例和自建的区别。视频和帖子可用来参考用户动作，实体 PICO 与断网部署的结论应来自设备验证。本次调研只引用上游文档和文件位置，产品代码可继续沿用本仓库实现。[B 站操作演示](https://www.bilibili.com/video/BV1JA4y1Z7of/) · [YouTube 操作演示](https://www.youtube.com/watch?v=4XN02GkcHUM) · [作者的 Reddit 讨论](https://www.reddit.com/r/selfhosted/comments/10zm73d/pairdrop_is_a_free_open_source_cross_platform/)

## 实体头显、模拟器与回环实测

**桌面浏览器 → 实体 B3110。** 同网另一台 Mac 和 B3110 都用中继的 Bonjour 主机名打开 `/nearby/` 并收到 HTTP 200。Ego 的真实文件选择器选取 `room.webp`，网页实际发送 1,600 × 900、164,839 字节的 JPEG。头显通过实体局域网邀请测试名称，操作人员在网页点击「允许并发送这张照片」，头显取回的 JPEG 与网页发送字节的 SHA-256 一致，端侧重建出 119,399 个高斯。从邀请到就绪单次 15.033 秒，包含人工确认。02:27 再次通过现场 `8791` 端口测试，实体头显在首页直接点选网页显示的随机名称。网页收到 B3110 邀请并点击「允许并发送这张照片」，得到「头显已接收」回执，自动打开原图。头显点「对齐并拾取」后进入了系统录屏记录的标定界面。网页停止共享后，该名称从中继名录退出。此次发送端均为桌面浏览器。[实体验证记录](../verification.md#附近发现收件与重建) · [中继目录与照片回执](../../server/nearby.mjs)

**默认 `/nearby/`。** 在 390 × 844 的真实 Ego 浏览器页面上，macOS mDNSResponder 使用仅限本机的 Bonjour 注册并按实例名解析成功。模拟头显通过 HTTP 邀请，网页在已有选片时允许并发送，也可先允许连接再从系统文件输入选图。横向 WebP 和透明竖 PNG 的发送、取回与入库字节 SHA-256 均一致。对应版本的 ACK 到达后打开原图，换图前三角位置不变。测试还核对了未变化照片的 HTTP 304 与断开后旧凭证失效。[附近网页端到端测试](../../tests/e2e/nearby-browser.mjs) · [中继协议检查](../../server/nearby.test.mjs)

**备用 `/phone/`。** 在 Mac 运行项目的 `createPortalServer()`，只监听 `127.0.0.1` 的临时端口，不注册 Bonjour。独立的无头 Ego Lite 打开实际页面，另一个 HTTP 客户端模拟头显，先建立观看会话并向 Mac 开长轮询。

| 检查 | 结果 |
| --- | --- |
| 手机网页输入八位码，点系统文件输入并选合成的 19 × 13 PNG | 该版页面显示已连接。观看端长轮询收到 `photo` 事件，状态进入 `staged`。 |
| 观看端继续主动读回照片 | 取回一张 19 × 13、850 字节的 JPEG。读回字节的 SHA-256 与中继登记值一致。网页对自选照片做了重新编码。 |
| 同一会话再次提交相同短码 | 返回 HTTP 200，并取得相同的发送端凭证，印证现有短码可复用。 |
| 只通过回环发送示例 `.local` 的 Host 和同源 Origin | `/phone/` 返回 200，向 `/api/pair` 提交无效码返回 404 `code_not_found`。此项覆盖 HTTP 主机校验。 |
| 固定标定相框、留白命中和移出坐标 | 在 390 × 844 手机视口逐次使用真实样片、1200 × 180 纯白宽图和 180 × 1000 暗色竖图，相框均为 366 × 634。两种留白中起拖均未产生拿取，照片内起拖分别匹配图像坐标 (0.22, 0.27)，最终放下。横屏时工具栏仍位于框外。[手机相框回归测试](../../tests/e2e/phone-frame.mjs) |
| iPhone 17 Pro、iOS 27.2 模拟器的系统 Safari | 从同一临时会话的配对链接打开页面，点选瀑布样片后中继收到 1536 × 1024、533,720 字节。再从 Safari 调起系统照片选择器选择厨房竖图，中继收到 1536 × 2752、1,801,740 字节。两张 1206 × 2622 系统截屏中，逐像素核对的三个黄色角标边界完全一致。 |

回环地址在浏览器中被视为安全上下文。实体手机仍需分别验证其浏览器上的 `.local` 解析、HTTP 提示、NFC 读取和所在 Wi-Fi 的隔离策略。用个人手机复测时，应记录网页显示的名称、头显是否列出它、手机看到的请求方和收件回执。戴机对齐与拾取还需核对实际画面。[安全上下文与回环地址](https://developer.mozilla.org/en-US/docs/Web/Security/Defenses/Secure_Contexts) · [待佩戴核对的项目](../verification.md)
