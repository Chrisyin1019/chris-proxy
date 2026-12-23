# Chris Proxy 正式版建置

公開版使用 GitHub Releases，只使用 Android 系統信任的 TLS 憑證。請勿把節點、訂閱、內部主機、簽章材料或裝置記錄放入專案。

## 簽章

1. 在專案外建立私人簽章設定檔，僅允許建置帳號讀取。設定 `CHRIS_PROXY_RELEASE_PROPERTIES` 指向該檔案的絕對路徑。
2. 設定檔需包含 `storeFile`、`storePassword`、`keyAlias`、`keyPassword` 以及 `certificateSha256`。最後一項為預期的簽章憑證 SHA-256，可用 `keytool -list -v` 核對。亦可用 `CHRIS_PROXY_SIGNER_SHA256` 傳入預期指紋。
3. 使用同一正式簽章與遞增的 versionCode 才能覆蓋安裝。自行建置的不同簽章不能覆蓋原版。建置流程會在缺少設定或憑證不符時停止封裝。
4. 執行下列指令並核對最終 APK。請使用安裝的建置工具版本。

```sh
./gradlew :app:testReleaseUnitTest :app:lintRelease :app:assembleRelease
"$ANDROID_HOME/build-tools/36.0.0/apksigner" verify --print-certs app/build/outputs/apk/release/app-release.apk
sha256sum app/build/outputs/apk/release/app-release.apk
```

## GitHub 公開版

不設定 `CHRIS_PROXY_UPDATE_URL` 和 `CHRIS_PROXY_MIRROR_ROOT`。正式標籤須為 `vX.Y.Z`，對應 APK 的 `versionName` 為 `X.Y.Z`，每次發版須提高 `versionCode`。將原簽章 APK 命名為 `Chris-Proxy-X.Y.Z-arm64.apk` 並附上 `SHA256SUMS`。確認 GitHub API 的 `releases/latest` 回傳附件狀態 `uploaded`、正確的大小和 `sha256:` 摘要。

公開更新來源固定為本專案。自行分叉時，須同步修改 `GitHubRelease` 中的儲存庫名稱與附件路徑的數字儲存庫 ID，並重測下載轉址。

## 選用的 HTTPS 更新來源

自訂單站需在建置時明確提供 `CHRIS_PROXY_UPDATE_URL`，之後可在 App 內修改。請勿把帳密或權杖寫入建置變數，這些網址會編入 APK。

雙站需同時提供主站清單與不同的鏡像根目錄，兩者均須公開信任的 HTTPS 憑證。範例使用保留網域。

```sh
export CHRIS_PROXY_UPDATE_URL=https://updates.example.org/assets/chris-proxy.json
export CHRIS_PROXY_MIRROR_ROOT=https://mirror.example.org/static/
```

主站套件放在主站根目錄，鏡像清單與套件分別放在鏡像根目錄下的 `updates/`、`downloads/`。兩站使用相同檔名 `Chris-Proxy-<版本>.apk` 和相同內容。除 README 所列欄位外，雙站清單還需包含 `platform` 為 `proxy`、`size` 為檔案位元組數、`containsNodeData` 為布林值 false。清單內的套件網址需完全符合該站位置。同版本內容衝突時停止更新。

## 開發版

自行設定 `CHRIS_PROXY_DEV_PASSWORD`，執行 `scripts/generate_debug_keystore.sh` 建立獨立開發用金鑰。建置開發版時使用相同環境變數。請勿將開發金鑰用於正式發布。
