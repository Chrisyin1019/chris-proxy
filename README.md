# Chris Proxy

Chris 系列的 Android 代理 App（`hk.chris.proxy`），針對 GrapheneOS / Android 17 保留正確的 SSID 權限邊界。

**[下載 1.5.1 正式版 APK](https://github.com/Chrisyin1019/chris-proxy/releases/download/v1.5.1/Chris-Proxy-1.5.1-arm64.apk)**　·　Android 8.0 以上　·　ARM64　·　[發行說明](https://github.com/Chrisyin1019/chris-proxy/releases/tag/v1.5.1)　·　[SHA-256](https://github.com/Chrisyin1019/chris-proxy/releases/download/v1.5.1/SHA256SUMS)

公開版沿用原正式簽章，不含預設節點或私人 CA。**1.5.0 公開版請先手動覆蓋安裝一次**，升級到 1.5.1 後可在「設定 → 檢查更新」直接查詢 GitHub Releases。

## 操作截圖

| 首頁與連線狀態 | 節點與延遲測試 | 新增節點 |
| :---: | :---: | :---: |
| ![首頁顯示目前模式與所選節點](docs/screenshots/home.png) | ![節點列表與測試全部延遲入口](docs/screenshots/nodes.png) | ![貼上連結或手動選擇協議](docs/screenshots/choice.png) |
| **分流規則** | **個別 App 的連線與 IP 版本** | **私人 DNS、廣告過濾與斷線保護** |
| ![分流規則與清單匯入](docs/screenshots/rules.png) | ![指定 App 的連線方式與目的 IP 版本](docs/screenshots/per-app.png) | ![網路、廣告過濾與系統 VPN 設定](docs/screenshots/settings.png) |

以上畫面取自 1.5.0 公開版的 Android 模擬器。示範節點使用保留網域，未啟動 VPN 或執行測速。點選截圖可查看原圖。

## 1.5.1 使用方式（正式版 29）

- 固定分頁依序為「首頁」「節點」「分流」「記錄」「設定」。點選目前分頁可回到該分頁主畫面，再點一次回到頁首。返回鍵先離開子頁，首頁按返回會退到背景。
- 首頁先顯示連線狀態與測試路線，接著是連線按鈕。下方列出出口 IP、所選節點、節點延遲、最近一次 HTTPS 驗證時刻及待處理項目。節點測速是獨立測試，Wi-Fi 例外直連時測速數字仍屬於所選節點。節點和規則的操作以置中對話框顯示。
- 在「分流」管理應用分流、規則集與清單。個人詞庫位於分流頁下方的「其他工具」。「設定」保留原有深淺色、Wi-Fi 例外、私人 DNS 和廣告過濾等選項。

### 連線與恢復

Java 前景服務使用既有 sing-box Go 核心。只有 TUN 就緒且經本機驗證入口取得有效 HTTPS 204 回應後，才顯示「已連線」。正常時約每分鐘檢查一次，優先請求 cp.cloudflare.com，失敗時嘗試 connectivitycheck.gstatic.com。檢測網站會看到該路線的出口 IP。首頁另向 ipinfo.io 查詢出口資料，停止連線時只在手動點選後查詢本地出口。

檢測優先使用代理路線，能辨認指定節點、全部直連和 Wi-Fi 例外。若只剩拒絕規則且無代理路線可測，顯示「規則已生效」。檢測結果只代表該測試路線，無法證明所有 App、DNS 和各個節點都能通訊。

斷網或切換網路時保留 VPN，恢復後重新驗證。代理失敗不會自動切成直連。明確設定的直連、區網、Wi-Fi 例外和排除 App 維持原有行為。若需要在程序被終止、重開機或 VPN 尚未建立時封鎖連線，請在 Android 系統設定開啟「一律啟用 VPN」及「封鎖未使用 VPN 的連線」。排除 VPN 的 App 也可能被系統封鎖。

## 分流（Surge 式）

- **出站模式**：規則模式／全局代理／全部直連，首頁一鍵切換。
- **有序規則列表**：由上往下比對，第一條符合的生效；每條規則直接指定去向：直連、封鎖、目前使用的節點，或**某個指定節點**。
- **規則 MVP（1.3.0-mvp）**：每條規則可獨立啟用／停用而不刪除；可在手機本機輸入網域、IP、App 套件名及目的埠做 dry-run；每次變更保留規則版本，可回退且回退前會自動再保存。dry-run 輸入不保存、不寫入記錄。
- **比對類型**：完整網域、網域後綴、網域關鍵字、IP/CIDR、App 套件名（可從已安裝 App 選）、目的埠（`443`、`8000-8080`、`80,443`）。
- **FINAL**：其餘所有流量的去向。
- 區域網路預設直連。App 禁止連線及 IP 版本限制優先。
- 修改規則、節點、DNS 時，若 VPN 正在執行會**熱重載**，不中斷連線；新設定驗證失敗則沿用舊設定並寫入記錄。
- 規則指定的節點被刪除時，該規則暫時改走目前節點，首頁與規則頁會提示。
- 舊版白名單／黑名單在第一次開啟時自動轉成規則（白名單 → FINAL 走代理，黑名單 → FINAL 直連）。
- **規則集（RULE-SET）**：一整份網域／IP 清單由一條規則決定走向，產生 sing-box 設定時合併成單一條陣列規則；來自網址的規則集每天開啟 App 時自動更新，也可手動更新。
- 可匯入 Loon / Surge 設定的 `[Rule]` 段落（`DOMAIN`、`DOMAIN-SUFFIX`、`DOMAIN-KEYWORD`、`IP-CIDR(6)`、`DST-PORT`、`FINAL`）；其他策略名稱一律對應「目前使用的節點」。不匯入腳本、重寫、MITM 或遠端規則集。

## 應用分流

從「分流規則 → 應用分流 → 選擇 App」搜尋名稱或套件名。每個 App 預設遵循規則且允許雙棧。點選已設定的 App 可恢復預設。

| 連線方式 | 行為 |
| --- | --- |
| 遵循規則 | 依目前模式、既有套件名與其他規則、FINAL 處理。 |
| 使用代理 | 在規則模式優先選擇目前節點。全部直連、區網及 Wi-Fi 直連例外仍然有效。 |
| 本地直連 | 在 VPN 內由本地網路連線，可保留 IP 版本限制。適用全局代理模式。 |
| 禁止連線 | VPN 運行時拒絕可辨識的 App 連線，包含區網和 Wi-Fi 例外。 |

可再選「僅 IPv4」或「僅 IPv6」。限制作用在 App 的目的 IP，並拒絕能歸屬該 App 的另一種 DNS 位址查詢。代理節點自身連線和遠端出口的 IP 版本由節點與上游決定。系統代查 DNS、共用 UID 或無法辨識來源的連線可能無法套用個別設定。需要系統層全面斷網時，使用 GrapheneOS 的 App 網路權限。

「不使用 VPN 的 App」完全略過 Chris Proxy。變更排除清單前須先恢復該 App 的分流預設，反向切換也須先取消排除。設定保存在本機，按套件名和簽章核對，未隨訂閱、分流規則或歷史版本轉移。

## 個人詞庫（1.4.0-mvp）

- 詞條、讀音／Rime 編碼、權重及啟用狀態全部離線保存在 App 私有目錄；最多 5,000 條。
- 可新增、編輯、搜尋、停用及刪除；每次有效變更保留本機版本，最多 10 版，回退前也會自動保存目前版本。
- 支援一行一詞、TSV 與 Rime 字典正文的貼上匯入。寫入前先顯示新增／更新／略過數量；重複詞條不會悄悄產生兩份。
- 只有使用者明確選擇匯出時，才把已啟用詞條複製成 Rime YAML 或中立 Fcitx TSV；詞條內容不寫入 App log。
- 這是供後續 Fcitx5 Android／Ubuntu Adapter 使用的中立資料層，**目前不直接改寫正在使用的 Fcitx/Rime 資料庫，也還沒有跨裝置同步**。

## 節點訂閱

節點頁 →「訂閱」：貼上訂閱網址（base64 或純文字的 vless／ss／hy2 清單；vmess、trojan 等目前不支援的類型會略過並告知數量）。更新時加入新節點、移除訂閱已刪除的節點，不動手動新增的節點，使用中的節點若仍存在會保持選取。每天開 App 自動更新，也可立即更新。網址以 Android Keystore 加密保存，並隨「App 設定檔」轉移。

## Wi-Fi 例外

設定 →「在這些 Wi-Fi 全部直連」。VPN 保持開啟，sing-box 以 `wifi_ssid` 規則（路由與 DNS 都套用）在這些網路全部直連；關掉 Wi-Fi 或換網路時自動恢復代理，不需手動。

## 外部快速導入網址清單

不用先開 App 複製貼上，以下方式都會先顯示**預覽**（條數、類型、略過幾行），選擇走向後才套用：

- 在瀏覽器、檔案管理員或聊天 App 選「分享」→「匯入到 Chris Proxy」（文字、單一網址或檔案皆可）。
- 用 Chris Proxy 開啟 `.txt`／`.list` 等文字檔。
- 連結 `chrisproxy://import?url=https://example.com/list.txt`（例如放在內部說明頁），點了會開預覽，不會自動套用。
- App 內：從網址、剪貼簿、檔案匯入。

支援格式：純網域（`example.com`、`.example.com`、`*.example.com`、整行網址）、Surge/Clash/Loon 規則行（`DOMAIN`、`DOMAIN-SUFFIX`、`DOMAIN-KEYWORD`、`IP-CIDR(6)`）、Clash YAML `payload`（含 `+.example.com`）、Adblock `||example.com^`、hosts 檔、IP/CIDR。正則、User-Agent、程序規則與 `@@` 例外不猜測，計為略過。單一清單上限 8 MB／20 萬條。

匯入時可選「存成規則集」（建議；網址來源會自動更新）或「拆成個別規則」（500 條以內，可逐條調整）。

## App 設定檔（轉移與備份）

設定頁 →「App 設定檔」，首頁不放導出／匯入入口。內容包含節點、目前節點、出站模式、規則與 FINAL、規則集（含內容）、Wi-Fi 例外、私人 DNS、廣告清單、深淺色。

**每次導出前都要驗證本人**：Android Keystore 的 P-256 簽章金鑰（優先 StrongBox，否則 TEE），每次使用都需生物辨識或螢幕鎖，簽章成功才導出；做法同 Chris Secure。

導出方式：
- **傳到另一支手機**（同一個 Wi-Fi，照 Chris Secure 兩段式配對）：舊手機顯示 QR（只有位址、一次性 token 與本次公鑰，不含設定）→ 新手機掃描並送出請求 → 兩邊顯示相同的六位核對碼 → 舊手機「核准並顯示 OTP」→ 新手機輸入 OTP（6 位、5 分鐘、單次、錯 5 次取消）→ 設定經 ECDH + AES-256-GCM 加密傳送。第一支持有效 token 的手機被綁定，其他手機即使知道 OTP 也無法領取。
- **加密設定檔 `.cpx`**：以一次性 10 碼轉移碼加密（PBKDF2-SHA256 31 萬次 + AES-256-GCM），可分享或存檔；轉移碼請另外告知。
- **JSON（明文）**：會先警告，仍需驗證本人。

匯入方式：掃描另一支手機的 QR、從文件（`.cpx` 或 `.json`）、貼上 JSON、從瀏覽器／網址下載（`chrisproxy://config?url=…` 亦可）。匯入前顯示摘要，可選「取代全部」或「合併」。

導出、匯入的畫面禁止截圖（FLAG_SECURE），離開即清除記憶體中的轉移碼、OTP 與檔案內容。

## 其他功能

- 指定 Wi-Fi（SSID）直連。離開時重新套用分流。
- 支援選用的 WARP 設定與前置代理。只有使用者主動選擇註冊時才送出註冊請求。
- 可選的本機檔案或線上 URL 廣告網域清單。不解密 HTTPS、不安裝 CA、不做 MITM。
- App 內使用的 DoH、DoT、DoQ 或 UDP 私人 DNS；不修改系統 Private DNS。
- 支援手動參數、分享連結、QR 掃描與使用者主動導出（導出前警告明文風險）；重複節點自動略過。
- HY2 分享連結保留密碼中的 `+`。網址列出的固定埠與範圍會完整納入跳埠清單，單埠網址也可用 `mport` 指定獨立清單。
- 節點提供的 `ca` 是 URL 編碼的 Base64 PEM 信任憑證，只用於該節點。HY2 `pinSHA256` 指整張憑證的指紋，目前內建核心只支援公鑰指紋，啟用這類節點時會顯示原因。[HY2 分享格式](https://v2.hysteria.network/docs/developers/URI-Scheme/) · [sing-box TLS](https://sing-box.sagernet.org/configuration/shared/tls/)
- 節點頁「測試全部延遲」：sing-box URL 測試，每個節點實際完成自身協定握手（HY2 QUIC、WireGuard、VLESS TLS/Reality、SS）並請求一個小網址後計時；未連線時在 App 內暫時起一個不建 TUN 的測試核心。失敗會顯示原因（逾時、憑證錯誤、伺服器拒絕等）。
- App 自身的流量（延遲量測、清單下載）不經過 VPN，直接走實體網路。
- 內建運行記錄，避免密碼、訂閱內容和完整流量進入記錄。

節點原文不以明文放在 `SharedPreferences` 或 log：使用 Android Keystore 的 AES-GCM 加密後才保存。導出是明確的使用者操作，透過 Storage Access Framework 由使用者選擇輸出位置；導出檔本身會是可攜的原始節點文字，App 不會偷偷建立另一份明文副本。

## 檢查更新

- **GitHub 公開版** 在「設定 → 關於 → 檢查更新」顯示 GitHub Releases。點選後查詢本專案最新正式版，略過草稿和預覽版。更新只使用該版本的 ARM64 APK，忽略先前儲存的自訂更新網址。
- **雙站版** 沿用原來的主站與鏡像。希望保留雙站更新的使用者請從原下載站更新。兩版共用套件名稱與簽章，覆蓋安裝公開 APK 會切換到 GitHub 更新。
- 有新版時會列出版本、大小和發行說明。可選「稍後」或「下載並安裝」，檢查和下載都能取消。
- 公開版只接受指定專案的 HTTPS 下載和一次 GitHub 附件轉址。下載後驗證大小、SHA-256、套件名稱、版本名稱、遞增的 Android 版本代碼及簽章，通過後才交給系統安裝器。

### 自行建置的更新站

建置時指定 `CHRIS_PROXY_UPDATE_URL` 可選用 HTTPS 清單。下載網址須與對應清單同主機、同埠，禁止轉址。雙站設定與簽章要求見 [建置說明](RELEASE.md)。

```json
{
  "package": "hk.chris.proxy",
  "version": "1.5.0",
  "versionCode": 28,
  "url": "https://example.com/chris-proxy-1.5.0.apk",
  "sha256": "64 個十六進位字元",
  "notes": "更新說明"
}
```

## 版本與驗收

1.5.1 採用 Java Android 前景服務和既有 sing-box Go 核心。實機測試範圍、已知限制和重現方式見 [測試紀錄](TESTING.md)。公開程式碼不含私人更新來源、內部 CA、正式金鑰或實機原始記錄。

## 權限選擇

- `ACCESS_FINE_LOCATION` + `ACCESS_COARSE_LOCATION`：SSID 是 location-sensitive Wi-Fi 欄位；不申請背景定位。
- Android 13+ `NEARBY_WIFI_DEVICES`：符合新版 Wi-Fi 權限模型。
- `ACCESS_WIFI_STATE`：讀取目前 Wi-Fi 狀態。
- `QUERY_ALL_PACKAGES`：App 分流需要把連線的 UID 對應到套件名，以及在規則編輯器列出 App；資料不離開裝置。GrapheneOS 側載不受 Play 政策限制，若上架 Play 需另行申報。
- `POST_NOTIFICATIONS`：Android 13+ 顯示 VPN 常駐通知。
- `REQUEST_INSTALL_PACKAGES`：只在使用者按下「立即安裝」後，把已驗證的同簽章 APK 交給系統安裝器；App 不自行安裝。
- `INTERNET`、`ACCESS_NETWORK_STATE`、`CHANGE_NETWORK_STATE`：代理連線、線上規則下載，以及追蹤 VPN 底層網路切換。
- VPN 的 `BIND_VPN_SERVICE`、前景服務權限：VPN 資料面生命週期。
- `targetSdk = 36`、`compileSdk = 36`：Android 17 上可運作；沒有把 Android 17 僅對 target 37+ 生效的 `ACCESS_LOCAL_NETWORK` 誤加進來。若未來直接用 LAN socket 並升 target 37，需另外設計該權限流程。

GrapheneOS 上仍可能因使用者關閉系統位置服務、撤銷附近 Wi-Fi 權限或工作設定檔政策而得到 `<未知 SSID>`；這不是把 SSID 猜成另一個網路的理由。

## 建置

```bash
export ANDROID_HOME="$HOME/Android/Sdk"          # Android SDK 36
export JAVA_HOME="$HOME/.jdks/jbr-17.0.14"       # JDK 17
./gradlew :app:testReleaseUnitTest :app:lintRelease
```

正式版簽章與版本流程見 `RELEASE.md`。公開 repo 不含簽章金鑰，`assembleRelease` 在沒有金鑰時會停止封裝。

## 使用範圍

- 不內建或推薦任何訂閱來源；只有使用者自己貼上的訂閱網址。
- 節點可用 `vless://`、`ss://`、`hy2://`、`hysteria2://`，或完整 WireGuard `[Interface]` / `[Peer]` 文字；不限定 `http(s)://`。
- 不把 MITM 叫模組；MITM 若將來要加入，必須是獨立、明示、另行授權的高風險功能。
- 不宣稱個人詞庫已接入 Fcitx5 引擎、選字學習或 Android／Ubuntu 同步；目前只完成可回退的本機詞庫與明確匯出邊界。
- 不在 Google Play 上架；目前以自簽 APK 側載與覆蓋更新。

## 授權與來源

本專案使用 GPL-3.0-or-later，完整條文見 `LICENSE`；sing-box Android `libbox` 也依 GPL-3.0 發布。作者標記為 Chris。若你的副本另有上游著作權人，請依 GPL 條款保留授權、來源與對應修改。
