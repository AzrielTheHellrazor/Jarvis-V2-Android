<p align="center">
  <img src="jarvis_v2_logo.jpg" alt="Jarvis V2 Logo" width="160" />
</p>

<h1 align="center">Jarvis V2 — Personal Telemetry & ActivityWatch Companion</h1>

<p align="center">
  Private Android fork of ActivityWatch with LAN-first + Tailscale auto-sync, power/sleep telemetry, and notification-pickup tracking.
</p>

---

## Features

- **Wi-Fi LAN-First + Tailscale Push Sync (`MacPushSyncWorker`):**
  - Automatically exports ActivityWatch buckets and pushes to the Windows PC receiver (`DESKTOP-CLFKMQB.local:5606` / `192.168.0.29:5606`), falling back to Tailscale (`100.103.157.100:5606`) when away from home.
  - Zero VPN battery drain when on home Wi-Fi.
- **23:15 Sync Reminder & One-Tap Sync (`SyncReminderWorker`):**
  - Checks if data was synced after `23:00`; if not, sends a notification with a **"Şimdi Sync Et"** action button.
  - Persistent **"PC'ye Sync Et"** action button in the foreground service notification.
- **Token-Authenticated Local/Remote API (`TailscaleApiServer`, port `5605`):**
  - Allows `GET /api/0/buckets/`, `GET /api/0/export`, and `POST /api/0/push-sync` from LAN or Tailscale CGNAT (`100.64.0.0/10`) with Bearer token auth.
- **Power & Sleep Telemetry (`PowerStateWatcher`):**
  - Logs `power_connected`, `power_disconnected`, `screen_on`, `screen_off`, `user_present` with battery percentage into `aw-watcher-android-power`.
- **Notification-to-Pickup Trigger (`NotificationTriggerTracker`):**
  - Correlates incoming notifications with screen unlocks within 15 seconds into `aw-watcher-android-triggers`.

## Architecture

- **Android App:** Kotlin + prebuilt `libaw_server.so` / `libaw_sync.so` (`arm64-v8a`)
- **Windows Receiver:** `aw_sync_receiver.py` listening on `0.0.0.0:5606` (`AW-Sync-Receiver` Scheduled Task) forwarding verified payloads to `http://127.0.0.1:5600/api/0/import`.
