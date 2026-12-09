# 拾景 · Photo Portal

[简体中文](README.md) · [繁體中文](README.zh-Hant.md) · **日本語** · [English](README.en.md)

[![奶蛙（Naiwa）がのけぞっておなかを抱えて笑う様子。左のスマートフォンには元の写真が映っている](docs/media/naiwa-laugh-preview.jpg)](docs/media/naiwa-laugh-demo.mp4?raw=1)

PICO Space Pro で写真の風景をつまみ、部屋に置いて奥行きを見られます。デモでは仮想の部屋、スマートフォン、手をオフスクリーンで描画しました。サンプルは奶蛙を含む 7 枚です。[大笑いする奶蛙のデモ（16秒・MP4）](docs/media/naiwa-laugh-demo.mp4?raw=1) · [実機テストの状況](docs/verification.md#pico-space-pro-真机) · [素材の出典](THIRD_PARTY.md#奶蛙大笑演示)（簡体字中国語）

## 目の前の写真を取り込む

スマートフォンの写真アプリかモニターで写真を開きます。PICO に [APK](https://github.com/Boulea7/pico-photo-portal/releases/latest/download/PhotoPortal.apk) をインストールし、「拾取眼前照片」を選んでカメラを許可します。没入画面では写真の縁をつまみ、指を離してもう一度つまんで確定します。「窗口取景」が開いたら「两秒后取景」（2 秒後に撮影）を選び、写真を正面に捉えて切り取り範囲を確認します。[二つの撮影方法](docs/demo.md#拾取眼前照片)
確定した画像は端末内で再構成します。映り込みや縁の隠れ方で鮮明さが変わります。B3110 で MR 画面を録画できました。利用者の実物の画面からの切り出しは未検証です。

## スマートフォンの元画像を送る

1. Mac、スマートフォン、ヘッドセットを端末間通信が可能な同じ Wi-Fi に接続します。Mac のリポジトリのルートで Node.js 22 以降を使い `npm start` を実行します。ターミナルの `/nearby/` で終わる URL をスマートフォンで開いてブックマークし、1 枚選んでページを開いたままにします。
2. ヘッドセットの「从手机发送原图」で「连接手机」を選び、「选择手机」でページと同じ名前を選びます。スマートフォンで「允许并发送这张照片」（許可して送信）をタップします。受信後はヘッドセットで「对齐并拾取」（位置を合わせて取り込む）を選び、スマートフォンの枠の左上（1）、右上（2）、右下（3）を順につまみます。次の写真は「换一张并发送」から送れます。

AirDrop や対応機種の Quick Share で 1 枚 Mac に送り、[Finder から転送](macos/send-selected-photo.command)する方法もあります。ヘッドセットで「Mac 选图…」を選び、Mac で許可します。そのほか、拾景アプリが入った端末からの直接接続、[LocalSend のリンク共有](docs/research/localsend.md)、「更多 → 其他连接方式」末尾のペアリングコードと QR コードが使えます。

[Mac でプレビュー](http://127.0.0.1:8787/) · [1 分間のデモガイド](docs/demo.md) · [プロジェクト文書](docs/README.md) · [写真転送方式の比較](docs/research/README.md) · [コントリビューションガイド](CONTRIBUTING.md)（簡体字中国語）
