# 拾景 · Photo Portal

[简体中文](README.md) · **繁體中文** · [English](README.en.md) · [日本語](README.ja.md) · [Русский](README.ru.md)

在 PICO Space Pro 上捏起照片，鬆手側移可看出視差。示範由拾景離屏算繪，房間、手機和手勢皆為模擬。圖庫內建 7 張範例照片。

[![奶蛙（奶娃）仰頭捧腹大笑，左側手機仍顯示原圖](docs/media/naiwa-laugh-preview.jpg)](docs/media/naiwa-laugh-demo.mp4?raw=1)

[奶蛙大笑示範（16 秒，MP4）](docs/media/naiwa-laugh-demo.mp4?raw=1) · [實機測試進度](docs/verification.md#pico-space-pro-真机) · [奶蛙素材來源](THIRD_PARTY.md#奶蛙大笑演示)（簡體中文）

## 只有電腦時

在專案根目錄用 Node.js 22+ 執行 `npm start`，在同一台電腦開啟[觀看頁面](http://127.0.0.1:8787/)，點「重演样片」。內建場景已預先建立。電腦處理自選照片前，請先[設定本機重建環境](depth_scene/README.md)。

## 拾取眼前的照片

在 PICO 安裝 [APK](https://github.com/Boulea7/pico-photo-portal/releases/latest/download/PhotoPortal.apk)，用手機內建相簿或在顯示器上全螢幕顯示照片。取景可離線使用，手機不用安裝 App。點選頭戴裝置上的「拾取眼前照片」並允許使用相機。在沉浸畫面中，捏住照片邊緣，鬆手後再捏合確認。若出現「窗口取景」，點「两秒后取景」，正對照片，再確認裁切範圍。[兩種取景方式](docs/demo.md#拾取眼前照片)

頭戴裝置會在本機重建確認的畫面，反光和邊緣遮擋會影響清晰度。

## 從手機瀏覽器傳送整張照片

1. Mac、手機、頭戴裝置連上可互通的同一個 Wi-Fi。Mac 在專案根目錄用 Node.js 22+ 執行 `npm start`。在終端機或頭戴裝置的「连接手机 → 手机上打开拾景网页」查看 `/nearby/` 網址。用手機瀏覽器開啟並收藏，選圖後保持網頁開啟。
2. 在頭戴裝置首頁點選手機網頁顯示的裝置名稱，也可在「连接手机」的清單點選。手機點「允许并发送这张照片」。收到後點「对齐并拾取」，依序捏住手機相框的 1 左上、2 右上、3 右下。換圖點「换一张并发送」。

核對頭戴裝置上的縮圖與手機上的編號相框。網頁保留完整構圖，但可能移除中繼資料或轉成最長邊不超過 3,072 像素的 JPEG。[圖片處理流程](web/phone/photos.js)

也可用 AirDrop 或相容的 Quick Share 將單張照片傳到 Mac，[從 Finder 傳送](macos/send-selected-photo.command)，在頭戴裝置選「Mac 选图…」，於 Mac 確認。其他入口有已裝伴侶程式的手機直連、[LocalSend 連結分享](docs/research/localsend.md)，以及「更多 → 其他连接方式」底部的配對碼或 QR 碼。

## 實機測試範圍

B3110 上的 0.1.2 獲准在使用期間存取相機後，從首頁開啟了視窗取景預覽，獨立診斷確認影像為 768 × 768 彩色。首頁點選傳送端、瀏覽器同意後，頭戴裝置收到公開範例照片並進入 MR。0.1.3 點「进入空间」後，實機錄影中可見實體鍵盤上方的瀑布範例與拿取提示，圖庫視窗收起，返回後可繼續操作。個人相簿照片裁切、實體相框三點對齊、配戴時徒手放置與側移仍待驗證。

[一分鐘示範指南](docs/demo.md) · [專案文件](docs/README.md) · [照片傳輸方式研究](docs/research/README.md) · [貢獻指南](CONTRIBUTING.md)（簡體中文）
