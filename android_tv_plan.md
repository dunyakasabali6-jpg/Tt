# EasyColab Android TV (Android 14 · `armeabi-v7a`) Uygulama Planı

Bu plan, `easycolab-master` deposundaki gerçek uç noktaların (`ColabNativeBridge.kt` ve `colab_bridge.py`) doğrulanmış envanterine ve `panel.html` istemci sözleşmesine dayanır.

## 1. Repoda Doğrulanan Uç Noktalar

### Google OAuth2 (`ColabNativeBridge.kt`)
- `https://accounts.google.com/o/oauth2/v2/auth` — PKCE yetkilendirme URL'si (`generateAuthSession`)
- `https://oauth2.googleapis.com/token` — kod/refresh token değişimi (`exchangeAuthCode`, `validAccessToken`)
- `https://www.googleapis.com/oauth2/v2/userinfo` — kullanıcı e-postası (`fetchUserEmail`)
- **Mevcut kapsamlar (satır 104–108):** `userinfo.profile`, `userinfo.email`, `cloud-platform`, `colaboratory`, `drive.file`

### Colab Tunnel API (`https://colab.research.google.com`)
- `GET /tun/m/ccu-info` — CU bakiyesi ve saatlik harcama hızı (`fetchAuthStatus`)
- `GET /tun/m/assignments` — aktif runtime listesi ve `runtimeProxyInfo` (`listAssignments`)
- `GET` + `POST /tun/m/assign` — örnek ayırma (`nbh`, `variant=GPU`, `accelerator=T4|L4|A100|H100|G4`, opsiyonel `shape=hm`; `allocateFreshSession` — `CPU` seçilirse `variant` ve `accelerator` gönderilmez)
- `GET` + `POST /tun/m/unassign/{endpoint}` — örneği sonlandırma (`unassignEndpoint`)
- `GET /tun/m/{endpoint}/keep-alive/` — oturum canlı tutma (`keepalive`, `X-Colab-Tunnel: Google`)

### Jupyter Runtime Proxy (`runtimeProxyInfo.url`)
Tüm isteklerde `authuser=0` ve `colab-runtime-proxy-token` (hem query param hem `X-Colab-Runtime-Proxy-Token` / `Authorization: Bearer`) kullanılır:
- `GET /api/kernels` — runtime hazır olma kontrolü ve aktif çekirdek listesi (`waitForRuntimeReady`, `resolveOrStartKernelId`)
- `POST /api/kernels` — yeni çekirdek başlatma
- `DELETE /api/kernels/{id}` — fazla çekirdekleri kapatma (`cleanExtra = true`)
- `PUT /api/contents/{path}` — base64 formatında dosya yükleme (`uploadFileToColab`)
- `WSS /api/kernels/{id}/channels` — Jupyter 5.3 WebSocket üzerinden `execute_request` (`executeCodeOnKernel`)

---

## 2. Repoda Olmayan ve Eklenecek Parçalar

1. **Yerel LAN HTTP Sunucusu (`panel.html` sözleşmesi):**
   - Repoda telefon tarayıcısına hizmet veren bir HTTP sunucusu yok.
   - Android 14 + `armeabi-v7a` uyumluluğu için ek `.so` native kütüphane gerektirmeyen saf JVM/Kotlin HTTP sunucusu (`NanoHTTPD` veya `Ktor CIO`) kullanılacak.
   - Sunulacak uç noktalar:
     - `GET /` → güncellenmiş `panel.html` (Kumanda sekmesi kaldırılmış; `T4` ve `CPU` seçenekleri korunmuş)
     - `GET /api/status`
     - `GET /api/logs?since=N`
     - `GET /api/events?since=N`
     - `POST /api/exec`, `POST /api/interrupt`, `POST /api/restart`
     - `POST /api/drive/mount`
     - `POST /api/upload?req=ID&name=AD`, `POST /api/upload/done?req=ID[&cancel=1]`, `POST /api/input`
     - `POST /api/wake`, `POST /api/disconnect`
     - `GET /api/oauth/start`, `POST /api/oauth/code`

2. **Jupyter WebSocket Genişletmeleri (`ColabNativeBridge.kt`):**
   - Mevcut `executeCodeOnKernel` yalnızca `stream` ve `error` mesajlarını topluyor ve `allow_stdin = false` gönderiyor.
   - Eklenecekler:
     - `allow_stdin = true` + `input_request` → `need` (`kind: "input"`) olayı + `input_reply` gönderimi (`/api/input`)
     - `execute_result` ve `display_data` (`text/plain`, `text/html`, `image/png`, `image/jpeg`) → `/api/events` kuyruğuna aktarımı
     - `POST /api/interrupt` için Jupyter `POST /api/kernels/{id}/interrupt`
     - `POST /api/restart` için Jupyter `POST /api/kernels/{id}/restart`
     - Çekirdek açılışında `google.colab.files.upload()` shim'i enjekte edilerek dosya isteklerinin `need` (`kind: "upload"`) olayına yönlendirilmesi

3. **Gerçek Google Drive Bağlama ve Dosya Yükleme:**
   - Mevcut kod `drive.file` kapsamıyla `rclone mount easycolab_gdrive:EasyColab_Drive /content/drive/MyDrive` kuruyor; bu yalnızca uygulamanın oluşturduğu klasörü görür.
   - Gerçek My Drive için:
     - Kendi Google Cloud OAuth Client JSON'unuz (`saveCustomOAuthJson` zaten var) ile tam `https://www.googleapis.com/auth/drive` kapsamı kullanılacak, `rclone mount easycolab_gdrive: /content/drive/MyDrive` kök dizine bağlanacak.
     - Alternatif olarak Colab yerel `drive.mount('/content/drive')` (`colab_request` / DriveFS) akışı desteklenebilir.
   - Dosya yükleme (`/api/upload`): `PUT /api/contents/content/{ad}` ile `/content/` altına yazılacak; Drive bağlıysa opsiyonel olarak `/content/drive/MyDrive/` altına da kopyalanacak.

4. **Telemetri (`vram`, `ram`, `disk`, `uptime`):**
   - Colab API'sinde doğrudan VRAM/RAM/Disk uç noktası yok.
   - Arka planda ayrı bir hafif yardımcı çekirdek (veya boşta kalan çekirdek) üzerinden periyodik `nvidia-smi`, `/proc/meminfo` ve `shutil.disk_usage('/content')` sorgusuyla `/api/status` beslenecek; kullanıcı kodu çalışırken ana çekirdeği bloklamayacak.

5. **Android 14 (`targetSdk 35`) ve TV Uyumluluğu:**
   - `AndroidManifest.xml` içine `FOREGROUND_SERVICE` + `FOREGROUND_SERVICE_DATA_SYNC` izinleri ve `foregroundServiceType="dataSync"` servis tanımı eklenecek (TV arka plandayken HTTP sunucusu ve yüklemelerin kesilmemesi için).
   - TV ekranında telefonun bağlanacağı `http://<TV-IP>:<PORT>` adresi ve QR kodu gösterilecek (Android TV `LEANBACK_LAUNCHER` opsiyonel olarak eklenebilir).

---

## 3. Son Güncellemeler
- **Tutarsızlık giderildi:** 2. bölüm 1. maddedeki `GET /` açıklaması `NOTLAR.md` ile uyumlu olacak şekilde (`T4` ve `CPU` seçenekleri korunmuş) güncellendi.
- **Adım 1 tamamlandı:** Ayrıntılı 5 adımlı yol haritası `ADIM_ADIM_PLAN.md` dosyasına çıkarıldı; `panel.html` sözdizimi hatası düzeltildi, `android_app_main/app/src/main/assets/panel.html` ve `LocalPanelServer.kt` iskeleti pakete eklendi.


## 4. Güncel Mimari Durumu
Önceki planın uygulama katmanı sonradan sadeleştirilmiştir: Compose/Material3/Media3 ve eski Studio kaynakları kaldırılmış; `android_app_main/` altında altı Kotlin dosyası, klasik `View` tabanlı `MainActivity` ve ayrı `:tv` headless servis süreci bırakılmıştır. Eski `TvConnectScreen` ve ayrı `android_app/` dizini artık projede bulunmaz.
