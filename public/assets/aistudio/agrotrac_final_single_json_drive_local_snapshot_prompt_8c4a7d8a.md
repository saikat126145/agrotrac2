# Final Update Prompt for AgroTrac Ledger App (Single JSON Snapshot Backup & Native Google Drive Auth)

I am providing my existing **AgroTrac Ledger App** (`index.html`). Please update it following ALL requirements below **without breaking any existing UI, calculations, Bangla/English offline typing, Welcome screen, Theme/BG, or Expense/Bill/History features.**

---

## 1. Google Drive Login (Direct, Any User Gmail, Once Only)
* Inside Android APK (`window.AndroidAuthBridge` available):
  * Use native Android Google Play Services `AuthorizationClient` (`drive.file` + `userinfo.email`). NO WebView popup OAuth, NO `Error 400`.
  * Once connected, save session meta (`driveUserEmail`, `driveAccessToken`, `expiresAt`, `folderId`) so the user does NOT have to reconnect every time.
  * Support **Connect / Switch Gmail / Disconnect** from Settings.
* Add global callbacks on `window`:
  * `window.onNativeGoogleAuthSuccess = async function(accessToken, email)`
  * `window.onNativeGoogleAuthError = function(msg)`
  * `window.onNativeGoogleSignOut = function()`
* Keep Web OAuth working on desktop browsers.

---

## 2. Single JSON File Only (NO CSV Auto-Backup)
* Do **NOT** create or upload `AgroTrac_Ledger.csv` during auto-backup or manual backup in Google Drive or Local Folder.
* Create and reuse **ONLY ONE JSON file**: **`agrotrac_backup.json`** (both in Google Drive inside `AgroTrac Backups` folder and in the selected Local Folder).
* Once the file is created, **every future auto-backup must update that exact same `agrotrac_backup.json` file** (by file ID in Drive, and by overwriting the same file in the Local Folder). Do NOT create duplicate files.

---

## 3. Non-Destructive Snapshot History (Delete in App ≠ Delete from Backup)
* Structure `agrotrac_backup.json` like this:
  ```json
  {
    "app": "AgroTrac",
    "version": 2,
    "updatedAt": "2026-12-26T18:42:00.000Z",
    "current": { "...full current app state..." },
    "snapshots": [
      {
        "id": "snap_1766754720000",
        "date": "2026-12-26",
        "time": "06:42 PM",
        "timestamp": 1766754720000,
        "summary": "12 customers, 5 expenses",
        "data": { "...full app state copy..." }
      }
    ]
  }
  ```
* **CRITICAL RULE:** Deleting a customer, entry, payment, or expense inside the app must **NEVER** delete previous snapshots from `snapshots[]` inside `agrotrac_backup.json`.
* Every time auto-backup runs (both Google Drive and Local Folder), read the existing `agrotrac_backup.json` first, **preserve all existing `snapshots[]`**, append a new snapshot copy of the current state (or update today's snapshot list safely), and save the combined JSON back to the same file.
* Also remain backward-compatible when reading an older v1 JSON backup file (if `parsed.customers` exists without `snapshots`, treat it as a single selectable snapshot).

---

## 4. Unified Restore Popup (Same Rule for Google Drive & Local JSON)
* When the user clicks **Restore from Drive** OR **Restore from Local JSON** (from Settings or Local Backup modal), open a **Restore Popup** containing:
  1. **Search Box:** Filter snapshots by date (e.g. `2026-12-26`), time, or customer count/summary.
  2. **Date-wise Snapshot List:** Show each saved snapshot with Date, Time, and summary (e.g. number of customers & expenses).
  3. **Select & Restore:** The user selects **one** snapshot (radio/checkbox or button) and clicks **Restore Selected** — **ONLY that selected snapshot** is restored into the app immediately.
  4. **Delete Old Snapshots:** Each snapshot row has a **🗑️ Delete** button so the user can delete old unwanted snapshots directly from the popup, which updates the same `agrotrac_backup.json` file (in Drive or Local Folder).

---

## 5. Output Required
Return the complete, updated, ready-to-use single-file `index.html`.