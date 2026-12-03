# Mumla Hub（NAS 極簡 OTA + 本機日誌 + 即時滑雪地圖 + 裝置健康指標伺服器）

零外部依賴的輕量 Python Docker 服務（記憶體約 ~20-30 MB），可透過**路由器直接 Port Forwarding 至 NAS Docker** 或置於 HTTPS 反向代理後方，讓對講機不需直連 GitHub 即可完成：

- **OTA 自動更新**：快取 GitHub `dev-latest` 最新 APK，回傳 `sha256` 校驗值、支援 HTTP `Range` 斷點續傳，更新時保留前 1 版 APK 避免下載競態。
- **遠端除錯日誌儲存與檢視**：接收對講機上傳的壓縮 log（流式解壓防 Gzip Bomb、執行緒鎖 + 毫秒隨機檔名防覆寫、總容量配額控制），提供密碼保護網頁與 JSON API。
- **即時滑雪地圖與裝置遙測**：接收對講機 GPS 軌跡與可選 `metrics`（電量、RTT、掉包率、重連次數、FGS 狀態、Dirty Exit 等），於 `/map`、`/api/gps` 與 `/api/health` 檢視。

## 安全模型（直連公網必讀）

因本服務可直接透過小米路由器 Port Forwarding 暴露於公網，內建以下防護：

1. **Fail-Closed 認證**：
   - `HUB_TOKEN` 強制至少 **16 字元**、`LOG_VIEW_PASSWORD` 強制至少 **12 字元**；若未設定或過短，所有受保護端點一律拒絕服務回傳 `503 Service Unavailable`。
2. **讀寫密鑰分離**：
   - `HUB_TOKEN` **僅供寫入**（`POST /log`、`POST /gps`，填入對講機 `mumla_config.json` 的 `hubToken`）。
   - `LOG_VIEW_PASSWORD` **僅供檢視**（`GET /logs`、`/map`、`/api/gps`、`/api/health`）。
   - 預設 `ALLOW_SHARED_VIEW_TOKEN=false`，即使某支對講機遺失外洩 `hubToken`，攻擊者也無法檢視全隊 GPS 軌跡與所有日誌。若確實需要相容單一密碼，需明確設 `ALLOW_SHARED_VIEW_TOKEN=true`（強烈不建議）。
3. **防暴力破解與 DoS**：
   - 單 IP 滑動視窗認證失敗限流（預設 5 分鐘內失敗達 20 次回傳 `429 Too Many Requests`）。
   - 預設 `TRUST_PROXY_HEADERS=false`，防止公網直接連線時偽造 `X-Forwarded-For` 繞過限流。
   - 流式 Gzip 解壓上限（同時保護 `/log` 與 `/gps`）、15 秒 Socket 逾時與有界並發上限（預設 32）。
   - `/map` 與 `/logs` 全面採用後端白名單清洗 + 前端 `textContent`/`escapeHtml()` + CSP Nonce + Leaflet SRI。

## 端點總覽

| 方法與路徑 | 認證 | 說明 |
|---|---|---|
| `GET /health` | 公開 | 輕量存活檢查（Docker `HEALTHCHECK` 使用，不掃描磁碟、不含裝置資料） |
| `GET /latest` / `GET /api/apk/latest` | 公開 | 最新 OTA 版本中繼資料 JSON（含 `sha`、`sha256`、`published_ms`、`size`） |
| `GET /latest.apk` | 公開 | 下載快取 APK（支援 `Range` 續傳，附 `X-Mumla-Sha256`、`ETag`） |
| `POST /log` | `HUB_TOKEN` | 上傳純文字或 gzip 除錯日誌 |
| `POST /gps` | `HUB_TOKEN` | 上傳 GPS 定位點（單次最多 100 點）與可選 `metrics`（<= 4KB） |
| `GET /logs` | `LOG_VIEW_PASSWORD` | 網頁/JSON 日誌清單（支援 `?format=json`、`?user=`、`?reason=crash`） |
| `GET /logs/latest` | `LOG_VIEW_PASSWORD` | 最新一筆日誌純文字（支援 `?user=`、`?reason=`、`?download=1`） |
| `GET /map` | `LOG_VIEW_PASSWORD` | 互動式 Leaflet 即時滑雪定位地圖 |
| `GET /api/gps` | `LOG_VIEW_PASSWORD` | 當日全隊軌跡、距離與最新健康指標 JSON（支援 `?date=YYYY-MM-DD`） |
| `GET /api/health` | `LOG_VIEW_PASSWORD` | 各裝置最新健康快照（電量、RTT、掉包率、重連次數、FGS、Dirty Exit） |

## 外網檢視 / 撈取方式

- **瀏覽器檢視**：
  - `https://mumla.hiyoko-sam.com/logs` 或 `https://mumla.hiyoko-sam.com/map`
  - 帳號任意填寫、密碼填 **`LOG_VIEW_PASSWORD`**。
- **指令快速撈取**：
  - 最新一筆 log：`curl -H "X-Mumla-Token: <LOG_VIEW_PASSWORD>" https://mumla.hiyoko-sam.com/logs/latest`
  - 只看 Crash：`curl -H "X-Mumla-Token: <LOG_VIEW_PASSWORD>" "https://mumla.hiyoko-sam.com/logs?reason=crash&format=json"`
  - 裝置健康指標：`curl -H "X-Mumla-Token: <LOG_VIEW_PASSWORD>" https://mumla.hiyoko-sam.com/api/health`

## 快速部署步驟

### 1. 設定環境變數與資料夾權限
```bash
cp .env.example .env
# 編輯 .env，分別產生隨機字串填入 HUB_TOKEN（>=16字元）與 LOG_VIEW_PASSWORD（>=12字元）
# 若從舊版 root 容器升級至非 root 容器，請先確保 ./data 目錄對容器內 mumla 使用者（UID 10001）可寫：
mkdir -p ./data && chown -R 10001:10001 ./data
docker compose up -d --build
```

### 2. 網路轉發模式
- **模式 A（目前環境：小米路由器直接 Port Forwarding 至 NAS Docker）**：
  - 保持 `.env` 內 `HUB_BIND_ADDR=0.0.0.0`、`TRUST_PROXY_HEADERS=false`，路由器轉發至 `<NAS_IP>:8088`。
- **模式 B（選用：同主機 Nginx / Synology 反向代理）**：
  - 在 `.env` 改設 `HUB_BIND_ADDR=127.0.0.1`、`TRUST_PROXY_HEADERS=true`，反向代理轉發至 `http://127.0.0.1:8088/`。

驗證：`curl http://<NAS_IP>:8088/health` 回傳 `{"status":"ok", "write_auth_ready":true, "view_auth_ready":true, ...}` 即成功。

### 3. 對講機設定（`/sdcard/mumla_config.json`）
```json
{
  "hubUrl": "https://mumla.hiyoko-sam.com",
  "hubToken": "與 .env 相同的 HUB_TOKEN（寫入專用）",
  "defaultServer": "wan",
  "servers": [ ... ]
}
```

## 執行單元測試

```bash
python -m unittest discover -s tools/mumla-hub -v
```
