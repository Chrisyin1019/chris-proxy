![Chris Proxy](docs/chris-proxy.svg)

<p align="center">
  <strong>Android 代理與分流</strong><br>
  依 App、網域或 Wi-Fi 決定連線方式。可直接新增節點，無需訂閱。
</p>

<p align="center">
  <a href="https://github.com/Chrisyin1019/chris-proxy/releases/download/v1.5.6/Chris-Proxy-1.5.6-arm64.apk"><strong>↓ 下載 1.5.6 正式版 APK</strong></a>　·　
  <a href="https://github.com/Chrisyin1019/chris-proxy/releases/tag/v1.5.6">發行說明</a>　·　
  <a href="https://github.com/Chrisyin1019/chris-proxy/releases/download/v1.5.6/SHA256SUMS">SHA-256</a>
  <br>Android 8.0 以上　／　ARM64　／　GPL-3.0-or-later
</p>

> **已使用雙站版？** 請從原下載站更新，以保留雙站更新功能。上方 APK 使用 GitHub Releases，覆蓋安裝會切換更新來源。

**1.5.6** 切換模式、Wi-Fi 或行動數據卡時會重新整理 DNS，減少舊位址殘留。可到「記錄 → DNS 診斷」查看解析來源、分流和異常回覆。

## 操作截圖

| 連線狀態 | 節點與延遲 | 分流規則 |
| :---: | :---: | :---: |
| ![首頁與測試路線](docs/screenshots/home.png) | ![節點列表與批次測速](docs/screenshots/nodes.png) | ![應用分流與規則清單](docs/screenshots/rules.png) |

<details>
<summary>查看新增節點、個別 App 和網路設定</summary>

| 新增節點 | 個別 App | 網路與廣告過濾 |
| :---: | :---: | :---: |
| ![選擇協議或貼上連結](docs/screenshots/choice.png) | ![連線方式與目的 IP 版本](docs/screenshots/per-app.png) | ![Wi-Fi、私人 DNS 與廣告過濾](docs/screenshots/settings.png) |

</details>

截圖取自 1.5.0 公開版模擬器，使用示範節點。點選圖片可看原圖。

## 第一次使用

1. 到 **節點** 掃 QR 碼、貼上連結或手動輸入 VLESS、Shadowsocks、Hysteria 2 或 WireGuard 設定。
2. 到 **分流** 設定規則和未命中時的去向。個別 App 可選遵循規則、使用代理、本地直連或禁止連線，也能限制目的 IP 版本。
3. 在 **首頁** 選擇模式，按「開始連線」並同意 Android VPN 權限。常用 Wi-Fi 可在 **設定** 加入直連例外。

## 切換日常模式與指定 App

在首頁點 **規則模式 ▾ → 新增模式**。複製目前規則可以建立「日常模式」，也可以勾選一個或多個 App，讓其他 App 預設直連。

在 **設定 → 規則優先順序** 選擇 Wi-Fi 直連、應用分流或規則優先。預設連到指定 Wi-Fi 時維持直連，離開才啟用剛選的模式。[自訂模式說明](docs/GUIDE.md#自訂模式) · [優先順序對照表](docs/GUIDE.md#wi-fi-直連)

<details>
<summary>查看 1.5.3 模式選單和 Wi-Fi 優先順序</summary>

| 離開指定 Wi-Fi 後使用所選模式 | 設定分流優先順序 |
| :---: | :---: |
| ![模式選單](docs/screenshots/modes-153.png) | ![規則優先順序](docs/screenshots/priority-153.png) |

以上為 Android 介面模擬預覽，使用示範設定。

</details>

## 如何判斷直連

| 首頁狀態 | 代表什麼 |
| --- | --- |
| 已連線 | 目前測試路線已通過 HTTPS 驗證。 |
| 直連已啟用 | 系統網路和本機入口可用，直連出口仍待驗證。保留 VPN 並自動重試。 |
| 等待網路 | 底層網路暫時不可用，恢復後重新驗證。 |

代理驗證失敗時不會自動切成直連。若要在程序停止或裝置重開時也限制連線，請參考[連線與恢復](docs/GUIDE.md#連線與恢復)。

## 版本與文件

GitHub 公開版 1.5.0 需要先手動覆蓋安裝一次。從 1.5.1 起，可到「設定 → 檢查更新」取得 GitHub 正式版。公開 APK 不含私人 CA、內部更新網址或預設節點。

[使用手冊](docs/GUIDE.md)　·　[權限與 GrapheneOS](docs/GUIDE.md#權限選擇)　·　[測試紀錄](TESTING.md)　·　[建置與簽章](RELEASE.md)　·　[授權條款](LICENSE)

Chris Proxy 由 Chris 維護，使用 sing-box Go 核心。套件名稱為 `hk.chris.proxy`。
