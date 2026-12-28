# Excel 輸入目錄

將每日原始 Excel 直接放在 `<base-dir>/01_excel_input/`。正式主機的預設位置是：

```text
/app/fsap-monitor-util/fsap-month-report-develop/01_excel_input/
```

- 檔名為 `FSAP每日交易統計YYYYMMDD.xlsx`，例如 `FSAP每日交易統計20260801.xlsx`。
- 掃描不包含子目錄；壓縮檔、Excel 鎖定檔與改名後不符合規則的檔案不會匯入。
- 手動放檔、Web 上傳、SFTP 下載完成後，都需要執行 `ingest`。
- `ingest` 會把選定分頁轉成 `02_source_lake/<分頁>/<分頁>-YYYYMMDD.jsonl.gz`。
- 已存在的輸出會跳過；更正同日期 Excel 後，用 `ingest --date YYYYMMDD --force` 重建。
- 補歷史資料不要使用 `--limit 3`，它只檢查最新三份檔案。

## 大檔與失敗日期補匯入

新版採逐列讀取，不會先把整個分頁載入記憶體，也不會刪減 MON_LOG。分頁完整讀取、GZIP 關閉成功後才替換該分頁的輸出；若失敗，保留原本的完整輸出。這是每個分頁各自處理，不是整份 Excel 一次成功或全部回復。

若舊版出現 `Tried to read data ... 100,000,000`，可能是單一分頁解壓後超過 100MB，即使 Excel 本身只有十幾 MB 也會發生。請先部署修正後的 JAR，再依 [啟動與產生報表](../人類操作/啟動與產生報表.md) 的 `fsap` 指令補匯入，例如：

```bash
fsap ingest --date 20261219 --force
```

日期是檔名日期，不一定等於檔案內資料日期。確認 `failure=0`、`logs/ingest.log` 的各分頁筆數後，再重產受缺檔影響的月報。此問題與 Web 上傳大小上限、`java.io.tmpdir` 無關，單改這些設定無法修復舊版讀取方式。

原始 Excel 是重建資料的依據，請保留或歸檔。完整補檔指令見 [啟動與產生報表](../人類操作/啟動與產生報表.md)，分頁用途見 [每日交易統計資料說明](每日交易統計資料說明.md)。
