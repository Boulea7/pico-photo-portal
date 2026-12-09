# 从手机的 LocalSend 导入一张照片

2026-12-10 核对 LocalSend 1.19.0、协议 v2.2。已有 LocalSend 的 iPhone 或 Android 用户，可以在系统相册把当前照片分享给 LocalSend，也可以在 LocalSend 的发送页选图。再点「发送模式 → 通过链接分享」，让手机停留在分享页。此时手机提供下载服务，PICO 可以主动向手机取图，手机按默认设置会再请用户批准一次。这个流程省去安装拾景手机端，适用于逐张导入。用户在相册滑到下一张时，LocalSend 没有对外发布换图、锁屏、触摸或撤回事件。[LocalSend 协议 v2.2，含发现和两个传输方向](https://github.com/localsend/protocol/blob/62bd3406ec80d62f2ed46269cdc06c4dcc391083/README.md)

## 选择哪一端开服务

| 手机上的操作 | 连接由谁发起 | 在拾景中的用途 |
| --- | --- | --- |
| LocalSend 发送页点附近设备 | 手机向接收端 `POST /prepare-upload`，对方同意后返回 `sessionId` 和各文件的 token，手机再 `POST /upload` | PICO 必须能被手机访问；显示在附近列表只证明发现有结果。 |
| 发送模式选「通过链接分享」 | PICO 向手机 `POST /prepare-download`，收到授权及文件清单后，带 `sessionId` 和 `fileId` 执行 `GET /download` | 拾景内点「更多 → 其他连接方式 → 从 LocalSend 导入」，选来源，手机批准，然后在头显选择照片并查看。PICO 浏览器也可打开手机所示地址独立下载。 |
| 接收页选「通过链接接收」 | 浏览器访问开服务的一端，向其 `POST /prepare-upload` 和 `/upload` | 手机开启时，文件目的地是手机；若要让手机浏览器把图交给此模式的头显，头显仍要能被访问。 |

表中路径前缀均为 `/api/localsend/v2`。本轮在一台 B3110 上，头显访问自身局域网地址的 `:8787/api/health` 返回 200，三台同 WLAN 的 Mac 访问同一地址和端口均超时；头显主动访问其中一台 Mac 的 `:8787` 返回 200。这组结果支持优先测试头显拉取。LocalSend 的默认端口 53317、各手机热点和其他型号的入站情况需要各自验证。

## 如何让头显找到分享中的手机

LocalSend 默认通过 `224.0.0.167:53317/UDP` 发送 JSON，携带设备名、传输协议、TCP 端口和可选的 `download`。设备清单可以从报文的来源地址和所报端口建立。现有拾景使用 Bonjour `_pp-phone._tcp`；监听 `_localsend._tcp` 无法发现这种 UDP 报文。v2.2 允许用另一条 UDP 报文响应，官方 1.19.0 Rust 实现使用向公告方 `POST /register` 回连。因此，若只由头显发公告，能否收到手机回连仍取决于头显入站。优先监听手机公告，再由头显主动向该手机 `POST /register`。

**让服务器确认当前状态。** 官方 1.19.0 的 `/register` 响应实时检查 Web 下载服务。手机端的发现任务启动时读取 `protocol` 和 `download`；分享页另行重启 HTTP 服务，旧公告可能仍对应普通加密收件模式。用公告筛出候选地址，刷新已知地址的实际分享状态；看到 `download=true` 后才向用户列为可导入。对用户给定的地址，拾景 Java 客户端只读 `GET /info`，也能取得这个实时字段；v2.2 把此端点列为诊断接口，标准双向发现使用 `/register`。若用户明确选择默认的 HTTP 链接模式，则按这次选择验证 HTTP；加密来源使用其已核实的证书指纹。组播漏收时，手机显示的链接是确定入口。PICO 识别手机屏幕二维码的能力仍需实机验证，也可手动输入一次地址。

社区用户在 Windows 多网卡加 TUN 的环境中观察到组播未到 Wi-Fi，而同一台电脑的单播仍可用。这个案例解释了为何需要保留已知地址入口。另一例是两台 Android 可以显示分享页面和许可请求，但浏览器点击文件后始终收不到内容；上游合并的 #2756 修复了该次 `content://` 回归。验收应取回来自实际相册的字节并解码。[组播与单播表现不同的实测 #3750](https://github.com/localsend/localsend/issues/3750) · [Android 获准后仍收不到文件的实测及关联修复 #2359](https://github.com/localsend/localsend/issues/2359)

## 许可、重新连接和交给拾景的字节

- GUI 的链接分享默认使用 HTTP，自动批准默认关闭，用户可以开启 PIN 或加密。HTTP 模式用于可信局域网，PIN 控制申请权限，照片本身仍为明文。v2.2 把明文模式的 `fingerprint` 定义为设备自行生成的标识。加密模式的身份是证书 DER 的 SHA-256 指纹，普通原生 HTTPS 模式还使用客户端证书。首次核实设备身份后再固定指纹；明文发现消息或同名设备本身无法证明身份。上述默认值来自 1.19.0 的 `web_share_page.dart`、`persistence_provider.dart` 和 Rust HTTP 实现。
- 已获准的同一客户端可以向 `prepare-download?sessionId=…` 重新取清单。1.19.0 的会话还检查来源 IP，关闭分享会清除会话。文件请求是完整 GET；换地址、换分享或断网后应重新验证所分享的文件。由用户决定是否接受新的授权请求。协议没有跨会话续传或照片轮播保证。
- 下载响应类型是 `application/octet-stream`。清单内的 `fileType`、字节长度和实际图像解码才可用于导入；`sha256` 可省略。已有 `NearbyPhonePull` 接受 JPEG、PNG、WebP，单张上限 12 MiB。LocalSend 原样传来的 iPhone HEIC、过大图片需单独处理或在手机转成支持的格式。可以复用拾景的校验、暂存和重建。LocalSend 没有拾景自有的 ETag、照片修订和显示回执。

## 本机验证

开发 Mac 的 `/Applications/LocalSend.app` 为上游签名的 1.19.0（65），当时已有一个运行实例。已安装包注册了 Finder 文件打开入口和系统分享扩展。Finder「打开方式 → LocalSend」能把测试照片加入发送选区；其后从发送模式进入链接分享。上游 macOS `AppDelegate.swift` 接收文件，`send_tab_vm.dart` 负责开启分享页。`--hidden` 只控制启动显示，公开接口中未找到能在已有 GUI 背景会话直接开启指定文件分享的命令。GUI 实例的分享页、个人收件和偏好未用于此次验证。本机 GUI 包和当前 PATH 均没有独立的 `localsend-cli`。

实际互操作使用官方 1.19.0 ARM64 Linux CLI 和图形版发布包，两份归档均核对发布页 SHA-256。CLI、图形版和手机应用共享 Rust HTTP 实现。临时容器只有 `lo` 网卡。CLI 用 `W`、`S` 和文件选择器开启链接分享，图形版在 Xvfb 虚拟显示器中通过「发送模式 → 通过链接分享」开启。接收端通过 `127.0.0.1` 请求两张本地生成的 JPEG；两张尺寸分别为 96 × 64 和 64 × 80。没有物理局域网广播。

| 检查 | 实际结果 |
| --- | --- |
| 普通原生 HTTPS 上传 | 在隔离环境预先信任测试服务的公开证书并校验证书指纹，客户端出示自己的测试证书。接收端确认后，`register`、`prepare-upload`、`upload` 均 200，落盘字节一致。 |
| 链接分享与单向拉取 | 首页返回官方网页，`register` 返回 200 和 `download=true`。`prepare-download` 和 `download` 都返回 200，1,171 字节与原图逐字节一致，SHA-256 为 `bb917c80c83f27acf1ec1b4bd80db2b9177779653f14ccfd36623f1df004090a`。 |
| 已授权后重连 | 新建 TCP 连接，携原会话重新取清单再下载，仍与原图一致。关闭分享并切到「通过链接接收」后，`register` 报 `download=false`，旧下载返回 403。 |
| 两张中只取一张，再换分享 | CLI 在同一分享中列出两张不同 JPEG，客户端只请求第二张，932 字节与第二张原图一致。关闭后重新选择第二张，旧的第一张文件 ID 返回 403，新清单的文件下载成功。 |
| 拾景 Java 客户端与官方 CLI | 运行生产 `LocalSendClient` 和 `LocalSendInteropCheck`。第一次只选第二张，第二次先取第一张再用原会话刷新清单取第二张；三次收到 932、1,171、932 字节，均与期望文件逐字节一致。先在 Mac JVM 经本地 TCP 转发验证，再在仅有 `lo` 的同一容器使用 Java 17 直连复验。默认 Java 信任库连接该服务器的普通自签 HTTPS 端点时，在传图前按预期得到 `SSLHandshakeException`。 |
| 通过链接接收的方向与确认 | 对同一张图，接收端按 `N` 得 403；再次申请并按 `Y` 得 200，发送方上传成功，落盘字节与原图一致。CLI 的**下载**模式会自动批准浏览器请求。 |
| 图形版手动批准下载 | 默认「自动批准」未勾选。拾景 Java 客户端申请时，GUI 显示请求。先点 ×，`prepare-download` 返回 403，客户端没有取到清单或请求照片。再次申请点 ✓，依次从两张中选取第一张和第二张，复用会话，1,171 和 932 字节分别与期望文件一致。 |
| 图形版 PIN | 在分享页开启「需要 PIN」。生产 Java 客户端首次未给 PIN，收到 401。输入本次分享的正确 PIN，GUI 中再点 ✓，只下载指定的第二张并核实 932 字节。 |
| 图形版加密链接 | 在同一分享页开启「加密」。使用系统默认信任配置的 Java 客户端得到 `SSLHandshakeException`，在发送 PIN 或照片前结束。启用这种链接需额外实现经用户核实的证书固定。 |

图形版测试覆盖上游发布程序、真实分享按钮和拾景生产 Java 类。实体手机相册分享扩展、iOS 本地网络授权、PICO 的组播收到率、PICO 内导入并显示的动作，以及具体路由器的入站策略，各自需要在相应设备上验证。

LocalSend 应用仓库的 `LICENSE` 为 Apache-2.0；直接复用代码时应保留许可及适用声明。单独的 `localsend/protocol` 仓库在本次核对的提交没有独立 `LICENSE`。本次按公开接口验证互操作，未复制协议文档或引入应用源码。上游版本、CLI 发布包及对应源码见[官方 1.19.0 发布页](https://github.com/localsend/localsend/releases/tag/v1.19.0)。

## KDE Connect 的取舍

已有 KDE Connect 的两端可以先配对，再把相册文件分享给已配对设备。若拾景自己作为接收端，需要实现设备身份、首次配对、TLS 控制连接和 `kdeconnect.share.request`。在 LAN 后端，文件可以通过发送方提供的独立端口由接收方取回；能否全程由 B3110 发起连接还取决于控制连接如何建立。直接侧载 KDE Connect 还需把收到的文件交给拾景。本轮只核对其机制，未做 KDE Connect 或手机、PICO 之间的实际传输。[KDE Connect 官方实现与文件负载说明](https://github.com/KDE/kdeconnect-kde#how-does-it-work)
