# FindRoom Android（S24 FE 單邊硬體極限實驗）開發計畫與分工

> **實驗目標**：對方（iPhone）**維持純網頁 Safari、不裝 App、不動 Cloudflare 後端**，只在尋人端（Galaxy S24 FE）做原生 Android App 榨乾單邊硬體極限，驗證「單方面原生化」是否就足以讓近距離找人體驗發生質變。
>
> **對接基準版本**：`find-room` `origin/sound-ranging` @ `d446715`（協定 `v: 2`）

---

## 一、目前進度與 Phase 0 實機硬體結論（已完成）

### Phase 0：Galaxy S24 FE（`SM-S7210`, Android 17 / API 37）實測結果
1. **✅ 真雙麥 96 kHz 驗證完勝（核心主力）**
   - `CAMCORDER 96k` / `CAMCORDER 48k` / `MIC 48k` 均實際開啟兩顆獨立物理麥克風：`id=14 (bottom)` 與 `id=15 (back/top)`（反而是 `UNPROCESSED` 實測為 `FAKE_MONO` 假立體聲，已排除）。
   - 左右喇叭分開激發確認聲道極性：**Ch1 = 底部麥克風（近充電孔）**、**Ch0 = 頂部／背面麥克風**；右聲道為主底部喇叭。
   - 外部聲源實測雙端極值達 **`[-46.97 .. +47.99]` samples @ 96 kHz（等效聲學基線 ~17.0 cm）**，-90° ~ +90° 橫跨 **95 個取樣點**；2–10 kHz SNR ~73 dB、15–19 kHz 近超音波 SNR ~40–52 dB。
2. **❌ 正式放棄以環境影像特徵為主導的 ARCore VIO**
   - 空曠場所（公園、廣場、暗處）缺乏視覺特徵點，且實機測試在 Android 17 上 IMU 時間戳落後相機 64–74 ms 導致頻繁掉追蹤。
   - **相機今後只保留在「主動光源探測」**（辨識對方主動發出的閃爍／色彩編碼光源），不依賴環境紋理。
3. **➕ 額外確認的硬體（留作未來 Android ↔ Android 延伸）**
   - 實機內建 Bosch `BMP580` 氣壓計（12 Hz）、`Wi-Fi RTT`、`Wi-Fi Aware`、`GameRotationVector`（100 Hz 無磁偏）。

### Phase 1：S24 FE 雙麥實戰原型（已完成編譯、10/10 單元測試通過、已裝上實機）
- **端對端協定 100% 互通**：`SecureRoom`（HKDF-SHA256 + AES-256-GCM + AAD）與 `deriveCode` / `makeSignals` 已用 Node.js 跑 `public/secure.js` 與 `public/ranging.js` 產出的測試向量完成位元級驗證；OkHttp WebSocket 直接連現有 Cloudflare Durable Object，**不需重部署後端**。
- **單邊聲學與融合引擎**：
  - `CAMCORDER 96k` 真雙麥錄音 ＋ **僅右聲道（底部主喇叭）發聲**（避免雙喇叭梳狀干擾）。
  - **96 kHz CIR 直達波閘控雙麥 TDOA**：先用正規化 PHAT 白化匹配濾波抓出最早直達波，僅切 `[-0.45 ms .. +0.65 ms]` 直達窗再算 Ch0/Ch1 複數互相關，單元測試確認可忽略 2.5 ms 後從反方向打來的 2.5 倍強牆壁反射。
  - **100 Hz 無磁偏陀螺儀（`GameRotationVector`）＋ 360° 貝葉斯錐面交會**：每收到一段 iPhone 聲音 **0 ms 等候 WebSocket** 立即更新後驗；單發即顯示對稱機率亮弧，微轉手腕 45°–60° 即可收斂成實心箭頭，對準 ±12° 觸發震動回饋，同時整合雙向 BeepBeep 距離與 2 秒冷熱趨勢。

---

## 二、接下來 Android 端（Neon）的開發階段

### Phase 1.5：S24 FE ↔ iPhone Safari 實機對測與調校（下一輪立即進行）
1. **實機互通驗證與符號／常數校正**
   - 實測 iPhone Safari 開 `sound-ranging` 網頁 vs S24 FE App 進房、掃 QR、`sound-ask` → `relay` → `gap` 完整閉環。
   - 驗證 Ch0/Ch1 座標方向在實機指向時是否與畫面完全一致，並依實測資料微調 `BASELINE_CM`（初值 `16.8 cm`）與 `SELF_M`（初值 `0.10 m`）。
2. **室內多路徑與單向韌性強化**
   - **單向純聽模式**：即使距離偏遠或 iPhone Safari 麥克風聽不到 S24 FE（回報 `error: "other"`），只要 S24 FE 雙麥聽得到 iPhone 發聲，仍持續計算並鎖定方向（不因單邊測距失敗而中斷方向）。
   - **融合軀幹陰影特徵**：將已經算出的 `highLowTiltDb`（6–10 kHz vs 2–5 kHz 直達比）與 DRR 納入前後權重，提升背對或靠牆時的抗誤鎖能力。
   - **GPS 遠距過渡整合（可選）**：加上 Android GPS + 指南針顯示 > 15 m 的遠距離箭頭，讓實戰端能從遠處走到 1 公尺全程一鏡到底。

### Phase 2：主動光源「光學鎖相探測」（專解高噪音／開闊場域）
- **定位**：不靠環境視覺特徵（完全不用 ARCore），專門處理**商場、夜市、車站、演唱會等聲音失效的場景**。
- **Phase 2a（零改動相容現有 `beacon.js`）**：
  - S24 FE 送出既有 `{ kind: "call" }` 觸發 iPhone Safari 的 1.0 Hz 全螢幕閃爍。
  - S24 FE 用 **Camera2（低解析度 `160×120` 灰階）＋ 100 Hz `GameRotationVector` 去旋轉補償**，對像素跑 1.5–2 秒的 **1.0 Hz 時間域鎖相濾波（lock-in）**，抵消靜態燈光、鎖定 10–30 m 內閃爍的 iPhone 螢幕（目標 ±2°）。
- **Phase 2b（若 Web 端後續配合升級）**：
  - 支援高對比**等亮度色彩交替（例如青 `#00FFFF` ↔ 洋紅 `#FF00FF`，≤ 2 Hz 避開癲癇風險）**或房間金鑰編碼閃爍，大幅提高大白天／強背景光下的辨識率。

### Phase 3：A/B 量化對照與後續決策
- 同場地（3 m / 7 m 無遮擋、L 型轉角、高背景噪音）系統化比較 `Web ↔ Web` vs `S24 FE Native ↔ iPhone Web`：
  - 指標：首次鎖定秒數、方向誤差（度）、操作負擔（免原地轉 360°）、吵雜場域成功率。
- 視實驗結論決定是否擴充：
  - Android ↔ Android 原生互通（啟用已確認的 `Wi-Fi RTT` / `Wi-Fi Aware` ＋ `BMP580` 氣壓計同樓層判別）。
  - iOS 原生（UWB + 真雙麥）或 App Clip。

---

## 三、Web（Opus）與 Android（Neon）分工與協定契約

### 建議分工

| 負責端 | 專注目標 | 具體工作範圍 |
| :--- | :--- | :--- |
| **Opus（Web 主線 `find-room`）** | 持續提升純網頁雙邊體驗，並維持 **iPhone Safari** 作為被找端的穩定發聲與回報品質 | 1. 改善網頁測距／測向（時間戳對齊、步數與先驗修正、`compareTones` 移動友善化、機率亮弧與冷熱趨勢 UI）。<br>2. 強化 iPhone Safari 實測穩定性（錄音／發聲不中斷、權限流程、音量與狀態提示）。<br>3. 後續若評估可行，可在 `beacon.js` 補「色彩編碼閃爍」選項或在聲音協定補「單向高頻／近超音波能力協商」。 |
| **Neon（Android 實驗端 `find-room-android`）** | 嚴格相容 Web 協定，單邊榨乾 Android 硬體極限並提供實機對測數據 | 1. 實機調校 S24 FE 96 kHz 雙麥 CIR 閘控 TDOA ＋ 100 Hz 陀螺儀融合與單向韌性。<br>2. 實作 Camera2 ＋ 陀螺儀主動閃光鎖相偵測（直接相容現有 `beacon.js`）。<br>3. 產出 S24 FE ↔ iPhone Safari 實測 JSON log（含對端 Safari 表現觀察）回饋給 Web 端。 |

### 協定相容契約（避免兩邊迭代互撞）
1. **Cloudflare Worker (`src/worker.js`)**：維持 `v: 2` 盲轉送密文介面不變。
2. **現行互通協定（v1，雙方保持向後相容）**：
   - `state`：`{ name, away, beacon, soundOk, pos, seq }`
   - 聲音控制：`sound-ask` / `sound-yes` / `sound-no` / `sound-end`（`id` 為 `askId`）
   - 測距輪播：`relay`（`id`, `late`, `limit`）、`gap`（`id`, `n`, `mine: { gap, error, other: { clear, rise } }`）
   - 波形與排程：`2–10 kHz`, `SWEEP_S=0.05`, `COUNT=4`, `REST_S=0.05`, `JITTER_S=0.04`, `SLOT_S=0.67`, `FIRST_REST_S=0.3`, `deriveCode(roomKey, "find-room sound|${relayId}|${n}", 13)`
   - 主動光源：`call` / `hush`（1.0 Hz 螢幕閃光＋1–3 kHz 叫聲）
3. **未來協定擴充原則**：
   - **只加不刪**：例如在 `gap.mine.other` 補充 `level`、`snr`、`lead` 等選填欄位，舊端忽略不影響相容。
   - **若要改波形或排程**（例如固定 2 升 2 降 chirp、近超音波 15–19 kHz、或低頻雙向＋高頻單向混合模式）：建議透過 `sound-ask` 帶可選能力陣列（如 `caps: ["balanced-chirp", "ultra-15k"]`）做協商，對方未宣告該能力時自動退回現有 v1 波形，確保兩邊都能獨立部署與互測。
