# Architecture

## 畫面

首頁、節點、分流、記錄與設定使用固定的 Material 底部導覽。每個子頁保留所屬分頁的選取狀態。系統列、螢幕缺口與鍵盤的安全間距由根視圖統一處理。待處理項目位於首頁內容內，詳情使用對話框。

## Java 與 Go 核心

- Java 管理 Android 授權、網路事件、生命週期及探測。沿用 sing-box libbox 1.14.0 AAR，由 Go 執行原有 TUN、DNS、分流、代理協議與網路重設。
- 每次建立 VPN 後由服務持有原始檔案描述符，交給核心的描述符獨立複製。重新建立介面成功後才釋放舊介面。手動停止、系統撤權或服務銷毀時釋放保留的描述符。
- ProbePlan 讀取已編譯設定，僅在記憶體加入隨機帳密的本機 SOCKS 入口。專用規則按入口與帳號比對，未命中就拒絕。Wi-Fi 例外須 Java 和 Go 共同確認。原有 TUN 規則順序、FINAL 與 DNS 保持不變。
- LinkHealth 將網路切換、設定變動或逾時前的舊探測作廢。連續失敗先重設網路，只有本機入口連續三次失效才觸發探測所要求的核心重建。重試延遲上限為 60 秒。亮屏或回到前景會檢查超過 90 秒的舊結果。
- Go 呼叫超時且還持有 VPN 時保留介面並顯示核心無回應。呼叫返回時再嘗試重建。若呼叫持續卡住，使用者仍可手動中斷。程序生命週期以外的保護依賴系統 VPN 封鎖。

## External import

`MainActivity` 為 `singleTask`，`ACTION_SEND text/*`、`ACTION_VIEW content:// text/*` 與 `chrisproxy://import?url=` 都進入 `handleExternalIntent()`，只建立預覽，不會未經確認寫入規則。`RuleListParser` 正規化多種清單格式；`RuleSetStore` 把規則集內容存在 `files/rulesets/<id>.list`（classical 格式），中繼資料存 SharedPreferences。

## Runtime path

```text
MainActivity
  -> VpnService.prepare()
  -> ProxyVpnService (foreground, verify before RUNNING)
  -> CommandServer + LibboxPlatform
  -> sing-box libbox
  -> Android VpnService.Builder TUN
  -> outbounds: node-<id> per saved node, "proxy" selector (default = node in use), "direct"
```

`LibboxPlatform` 是 Android 系統邊界：建立 TUN、加入路由/DNS、保護核心 socket、回傳 Wi-Fi 狀態，並以 `ConnectivityManager.getConnectionOwnerUid` 提供連線所屬 App（App 規則需要）。

## Routing semantics

以下列出 TUN 流量的比對順序。檢測入口的專用規則不會比對 TUN。

1. 禁止連線的 App 優先拒絕，再進行 sniff、DNS 接管及 App 目的位址版本限制。
2. 私有位址和指定 Wi-Fi 例外直連。
3. 按廣告過濾範圍、App 指定直連或代理及出站模式處理。規則模式繼續依使用者規則和 FINAL 決定出站。只過濾代理時，在對應代理規則前比對廣告清單。
4. 全局代理及全部直連模式保留既有例外。封鎖型 FINAL 以最後一條拒絕規則實作。

設定變更先由 Libbox.checkConfig 驗證，失敗時保留舊設定。若核心在套用時失敗，保留 VPN 並進入恢復流程。
