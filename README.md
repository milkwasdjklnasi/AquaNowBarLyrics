# AquaNowBarLyrics v2.0 (跨裝置適配強化版)

針對懸浮歌詞 App 常見痛點重新設計，支援 Android 8.0 ～ Android 15+ 各品牌機型。

## 本版核心修正
1. **跨裝置防改版失效**：改以 `NotificationListenerService` + `MediaSessionManager` 為主力，搭配免費免金鑰的 **LRCLIB API** 抓取時間軸同步歌詞，支援幾乎所有音樂 App。
2. **低耗電無障礙備援**：`accessibility_lyrics_config.xml` 嚴格限定常見音樂播放器白名單並加入 350ms 節流，避免全系統監聽造成發熱與被殺後台。
3. **全螢幕與挖孔自動避讓**：透過 `WindowInsets` (`DisplayCutout`) 動態計算挖孔安全高度，支援橫向全螢幕（看片／玩遊戲）自動隱藏、手動拖曳位置與點按展開播放控制。
4. **Android 13+ 受限制設定引導**：主畫面內建權限狀態燈與一鍵跳轉「應用程式資訊」按鈕，解決側載 APK 開關反灰問題。

## 使用 GitHub Actions 自動編譯 APK
1. 在 GitHub 建立一個新 Repository（公開或私人皆可）。
2. 將本資料夾內的所有檔案（包含隱藏資料夾 `.github/`）上傳或 `git push` 到 `main` 分支。
3. 進入 GitHub 專案頁面的 **Actions** 分頁，等待 `Build AquaNowBarLyrics APK` 跑完（約 2～3 分鐘）。
4. 點進該次執行紀錄，在最下方 **Artifacts** 區塊下載 `AquaNowBarLyrics-APK`，解壓縮即可取得 `AquaNowBarLyrics-debug.apk` 安裝到手機！
