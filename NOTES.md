# EasyColab Android TV — Technical Notes

## Decisions
- The remote-control tab and `/api/tv` contract are removed.
- The runtime panel supports T4 and CPU (`GPUS = ["T4", "CPU"]`).
- T4 requests use `variant=GPU&accelerator=T4`.
- CPU requests use `variant=GPU` without the accelerator parameter.
- Google Drive mounts at `/content/drive/MyDrive`.
- Full MyDrive access requires a custom Google Cloud OAuth client JSON with `https://www.googleapis.com/auth/drive`.
- Android 14 and 32-bit `armeabi-v7a` remain supported without native `.so` libraries.
- The local panel uses the JVM/Kotlin NanoHTTPD server.

## Verified API endpoints
- Google OAuth2: authorization, token, and user information endpoints.
- Colab Tunnel: assignment, unassignment, keep-alive, and runtime assignment endpoints.
- Jupyter Proxy: kernel, contents, channels, interrupt, and restart endpoints.
- Panel API: status, logs, events, execution, input, upload, Drive, OAuth, file listing, and file download.

## Android implementation
1. `panel.html` is copied into `android_app_main/app/src/main/assets/panel.html`.
2. `LocalPanelServer.kt` serves `/` and implements `/api/*`.
3. `ColabNativeBridge.kt` implements Colab, Jupyter, OAuth, uploads, downloads, and telemetry.
4. `ColabPanelBridge.kt` exposes bridge state and queues to the panel.
5. `TvPanelServerHost.kt` manages the HTTP server and fallback ports.
6. `EasyColabTvService.kt` runs the server in a foreground Android service.
7. `MainActivity.kt` displays the LAN address, QR code, status, and port controls.

## File transfer
- Uploads are sent to `/api/upload?req=ID&name=NAME` and placed under `/content/`.
- When Drive is mounted, uploads are also copied to `/content/drive/MyDrive/`.
- File listing uses `GET /api/files?path=PATH`.
- Downloads use `GET /api/files/download?path=PATH`.
- Direct downloads are limited to 20 MB.

## Background operation
- The service uses `FOREGROUND_SERVICE_DATA_SYNC`.
- Android 15 limits data-sync foreground service usage to a 24-hour window with 6 hours of quota.
- Power and Wi-Fi locks improve continuity but cannot guarantee uninterrupted service.
- The TV UI can change the preferred local port without changing the Colab session.
