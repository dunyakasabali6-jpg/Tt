# EasyColab Android TV — Step-by-Step Implementation

## 1. Panel validation and Android asset placement
- Serve `panel.html` from `android_app_main/app/src/main/assets/panel.html`.
- Implement the local HTTP server with NanoHTTPD.
- Keep T4 and CPU runtime choices.
- Implement the phone layout and dark/light themes.

## 2. Panel API integration
- Connect status, logs, and event queues.
- Connect OAuth start/code/custom-client endpoints.
- Connect wake/disconnect/Drive endpoints.
- Connect execution, interrupt, restart, input, and upload endpoints.

## 3. Jupyter WebSocket integration
- Enable `allow_stdin`.
- Emit input/file requests as `need` events.
- Forward stream, result, display, error, and finished events.
- Add interrupt and restart support.
- Inject the Google Colab file-upload shim.

## 4. Google Drive and file transfer
- Save custom OAuth client JSON.
- Enable the full `drive` scope when a custom client is used.
- Mount MyDrive at `/content/drive/MyDrive`.
- Upload files to `/content/` and optionally MyDrive.
- List and download workspace files.

## 5. Telemetry and Android service
- Collect GPU, RAM, disk, and uptime telemetry.
- Run the server as a foreground service in the `:tv` process.
- Display LAN addresses and a QR code.
- Add battery optimization support.

## 6. Phone file panel and port fallback
- Default to port `18765`.
- Try fallback ports `18765`, `18766`, `18767`, `18768`, `24865`, `24866`, and `28765`.
- Fall back to an OS-assigned port when needed.
- Synchronize the active port between the service and MainActivity.
- Allow the TV user to change the preferred port.
- Mark Android device testing as pending for real AVD/TV hardware.
