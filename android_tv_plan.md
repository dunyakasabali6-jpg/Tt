# EasyColab Android TV Implementation Plan

## Verified endpoints

### Google OAuth2
- `https://accounts.google.com/o/oauth2/v2/auth`
- `https://oauth2.googleapis.com/token`
- `https://www.googleapis.com/oauth2/v2/userinfo`

### Colab Tunnel API
- `/tun/m/ccu-info`
- `/tun/m/assignments`
- `/tun/m/assign`
- `/tun/m/unassign/{endpoint}`
- `/tun/m/{endpoint}/keep-alive/`

### Jupyter Runtime Proxy
- `GET/POST /api/kernels`
- `DELETE /api/kernels/{id}`
- `PUT /api/contents/{path}`
- `WSS /api/kernels/{id}/channels`

All Jupyter requests use `authuser=0` and the runtime proxy token.

## Local Android server
- Serve `panel.html` from `GET /`.
- Expose status, logs, events, execution, interrupt, restart, input, upload, Drive, OAuth, files, and download endpoints.
- Bind to IPv4 LAN interfaces.
- Keep the API relative to the panel so it works on any selected port.

## File and Drive behavior
- Upload raw file bodies to `/api/upload`.
- Store them under `/content/`.
- Copy them to `/content/drive/MyDrive/` when Drive is mounted.
- Use Colab Contents API responses for file listing and downloads.
- Reject direct downloads larger than 20 MB.

## Android compatibility
- Minimum SDK: 26.
- Target SDK: 35.
- Primary architecture: `armeabi-v7a`.
- No native libraries are required.
- Use a foreground service for LAN server continuity.
- Use `MainActivity` for the QR code and local network address.
