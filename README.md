# GC313 Monitor

在 Galaxy Tab S12+ 即時預覽圓剛 GC313 Pro 的 USB 擷取畫面與聲音。App 可全螢幕顯示、依擷取卡回報的模式切換解析度、幀率與格式，以及顯示連線狀態。適用於 Android 15 以上。

## 安裝與接線

1. 在平板開啟 APK 並安裝。若 One UI 提示，請允許你用來開啟 APK 的 App 安裝此檔案。
2. 將 GC313 Pro 插上電源。用原廠線把支援 USB-C DP Alt Mode 影像輸出的裝置接到 **C1**。
3. 用支援 **5 Gbps 以上資料傳輸**的 USB-C 線，把平板接到 **C2**。如需外接螢幕，可用 GC313 Pro 的 HDMI 環出。
4. 開啟 **GC313 Monitor**。若畫面提示需要相機權限，點「重新連線」並允許，接著允許 App 存取 USB 裝置。
5. 收到畫面後，點預覽可切換全螢幕。點「擷取模式」可選擇卡片回報的解析度、幀率和格式。初次連線會嘗試 1080p60 MJPEG，擷取卡未宣告該模式時由 UVC 函式庫選擇預設模式。
6. 點「開啟聲音」並允許 Android 的麥克風權限，即可透過平板的媒體音訊輸出即時聆聽擷取卡聲音。App 只將確認來自 USB 擷取卡的音訊送到輸出。點「靜音」可停止監聽。

## 排查連線

- 顯示「等待擷取裝置」時，確認 C1 和 C2 接對、C2 使用 USB 3 資料線，並嘗試重新插拔。
- 已連線但黑畫面或卡頓時，確認影像來源有輸出，並從「擷取模式」試 1080p30 MJPEG 或 720p60（視裝置回報而定）。如有其他 App 正使用擷取卡，請先關閉。
- 顯示「等待音訊」時，確認訊號源正在輸出聲音。若有接其他 USB 音訊裝置，可先拔除那些裝置，再重新連接 GC313 Pro。用平板的媒體音量鍵調整聲音。
- 可用圓剛的 Live Streamer 測試同一組平板、線材和擷取卡，排除接線問題。關閉 Live Streamer 後再開啟本 App。
- 「收到影像」代表 App 已接收影格。若裝置送出全黑影格，仍會顯示該狀態。

## 編譯專案

以 Android Studio 開啟此目錄，或在已配置 Android SDK 35 與 JDK 17 的環境執行 `./gradlew :app:assembleDebug`。Windows 可改用 `gradlew.bat :app:assembleDebug`。APK 路徑是 `app/build/outputs/apk/debug/app-debug.apk`。

App 使用 Android USB Host 和 UVCAndroid。相機權限用於 Android 的 USB 影像裝置授權，麥克風權限用於 Android 的 USB 音訊輸入。APK 支援 arm64-v8a 與 x86_64。

### 發行版與第三方原始碼

執行 `./gradlew :app:assembleRelease` 可建置未簽章 APK。正式發行請以自己保管的 Android 發行金鑰簽署 APK。個人若要安裝自行建置的修改版，可用自己的金鑰簽章。若平板已安裝使用另一把金鑰的相同套件，請先解除安裝再安裝。

專案自有原始碼採 [MIT 授權](LICENSE)。第三方元件各自的授權及原始碼資訊見 [第三方授權目錄](app/src/main/assets/licenses)。APK 內的 `libusb1.0.so` 使用 LGPL 2.1。公開 Release 附上與 UVCAndroid 1.0.13 對應的上游原始碼壓縮檔，包含 `libuvccamera/src/main/jni` 下的原生程式及建置檔。

若要用修改過的函式庫重建 App，以 Android Studio 開啟上游 UVCAndroid 1.0.13 專案，依 Gradle 設定配置 Android SDK 和 NDK，執行 `./gradlew :libuvccamera:assembleRelease`。將產出的 AAR 加到本專案的 `app/libs/`，然後在 `app/build.gradle` 的 `dependencies` 內，用下列項目取代 `implementation 'com.herohan:UVCAndroid:1.0.13'`。第一行的檔名應與實際 AAR 一致。重建後可用自己的金鑰簽署並安裝。

```groovy
implementation files('libs/libuvccamera-release.aar')
implementation 'androidx.core:core:1.13.1'
implementation 'androidx.legacy:legacy-support-v4:1.0.0'
implementation 'androidx.appcompat:appcompat:1.6.1'
implementation 'androidx.annotation:annotation:1.8.0'
implementation 'cn.hutool:hutool-core:5.8.35'
```

## 參考資料

- [圓剛 GC313 Pro 規格](https://www.avermedia.com/tw/product-detail/charging-dock-GC313Pro)
- [圓剛 Android 接線教學](https://www.avermedia.com/tw/support/faq/how-to-use-the-live-streamer-app-on-android-devices)
- [台灣三星 Galaxy Tab S12+ 規格](https://www.samsung.com/tw/tablets/galaxy-tab-s/galaxy-tab-s12-plus-gray-256gb-sm-x840nzaabri/)
