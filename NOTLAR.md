# EasyColab Android TV — Teknik Notlar ve Özet

## 1. Kullanıcı Tercihleri ve Kararlar
- **Kumanda sekmesi:** `panel.html` içinden ve API sözleşmesinden (`/api/tv`) tamamen kaldırıldı.
- **GPU / CPU seçenekleri:** `T4` ve `CPU` ikisi de panelde bırakıldı (`GPUS = ["T4", "CPU"]`).
  - `T4` seçilirse `/tun/m/assign` isteği `variant=GPU&accelerator=T4` ile gider.
  - `CPU` seçilirse `variant=GPU` ve `accelerator` parametreleri gönderilmez (CPU örneği açılır).
- **Gerçek Google Drive:** Mevcut `ColabNativeBridge.kt` yalnızca `drive.file` kapsamıyla `EasyColab_Drive` klasörünü `rclone` üzerinden bağlıyor. Gerçek `MyDrive` kökü için `saveCustomOAuthJson` ile kendi Google Cloud OAuth Client JSON'unuzu yükleyip tam `https://www.googleapis.com/auth/drive` kapsamı kullanmanız gerekir.
- **Dosya yükleme hedefi:** `/api/upload` ile gelen dosyalar `PUT /api/contents/content/{dosya}` üzerinden `/content/` altına yazılır; Drive bağlıysa `/content/drive/MyDrive/` altına da kopyalanabilir.
- **Hedef cihaz:** Android 14 (`targetSdk 35`), `armeabi-v7a` (32-bit ARM). Ek `.so` native kütüphane kullanılmayacak; yerel HTTP sunucusu saf Kotlin/JVM (`NanoHTTPD` veya `Ktor CIO`) olacak. Android 14'te bağlantının kesilmemesi için `FOREGROUND_SERVICE_DATA_SYNC` gerekir.

## 2. Repoda Doğrulanan Uç Noktalar
- **Google OAuth2:** `accounts.google.com/o/oauth2/v2/auth`, `oauth2.googleapis.com/token`, `www.googleapis.com/oauth2/v2/userinfo`
- **Colab Tunnel:** `/tun/m/ccu-info`, `/tun/m/assignments`, `/tun/m/assign`, `/tun/m/unassign/{endpoint}`, `/tun/m/{endpoint}/keep-alive/`
- **Jupyter Proxy:** `GET/POST /api/kernels`, `DELETE /api/kernels/{id}`, `PUT /api/contents/{path}`, `WSS /api/kernels/{id}/channels`

## 3. Kotlin Tarafında Eklenecekler
1. `panel.html` dosyasını `android_app_main/app/src/main/assets/panel.html` konumuna koyup yerel HTTP sunucusundan (`GET /`) sunmak. *(Adım 1 kapsamında asset kopyalandı ve `LocalPanelServer.kt` iskeleti eklendi.)*
2. `panel.html` sözleşmesindeki tüm `/api/*` uç noktalarını (`status`, `logs`, `events`, `exec`, `interrupt`, `restart`, `drive/mount`, `upload`, `upload/done`, `input`, `wake`, `disconnect`, `oauth/start`, `oauth/code`) yazmak.
3. `ColabNativeBridge.kt` içindeki `executeCodeOnKernel` fonksiyonunu `allow_stdin = true`, `display_data`, `execute_result`, `input_request` ve `google.colab.files.upload()` shim'ini destekleyecek şekilde genişletmek.
4. VRAM/RAM/Disk telemetrisi için ayrı bir hafif çekirdekten periyodik `nvidia-smi`, `/proc/meminfo` ve `shutil.disk_usage('/content')` okumak.

## 4. Son Güncellemeler (Adım 1 Tamamlandı)
- **`panel.html` sözdizimi hatası giderildi:** Dosya sonunda kalan Kumanda sekmesi artığı (`if(navigator.vibrate)... post("/api/tv",...)};`) temizlendi; `node --check` doğrulamasından geçti.
- **Demo modu güncellendi:** `panel.html` içindeki sahte `/api/wake` yanıtı artık `CPU` seçiminde `vram: {used:0, total:0}` ve `gpu: "CPU"` döndürüyor.
- **Adım adım plan çıkarıldı:** 5 adımlı yol haritası `ADIM_ADIM_PLAN.md` dosyasına eklendi.
- **Adım 1 çıktıları eklendi:** `android_app_main/app/src/main/assets/panel.html` ve `android_app_main/app/src/main/java/com/easycolab/tv/LocalPanelServer.kt` pakete dahil edildi.


## 5. Adım 5 Güncellemeleri
- `ColabNativeBridge.pollTvTelemetry()` ayrı yardımcı Jupyter çekirdeği üzerinden GPU (`nvidia-smi`), RAM (`/proc/meminfo`), disk (`shutil.disk_usage`) ve Drive mount durumunu alır.
- `ColabPanelBridge`, yalnızca son 15 saniyede `/api/status` isteği geldiyse telemetriyi en fazla 5 saniyede bir toplar; istek gelmezse Jupyter telemetri/WebSocket döngüsü uyur ve yeni istekle hemen uyanır. Runtime keep-alive aralığı 40 saniyedir; kayıtlı endpoint üzerinden normal durumda tek hafif HTTP isteği gönderilir, endpoint eskimişse assignment keşfine geri dönülür. HTTP sunucu havuzu 3 worker ile sınırlandırılmıştır. `MainActivity.onStop()` QR bitmapini ImageView’den ayırıp serbest bırakır; yeniden görünür olduğunda QR tekrar üretilir. Durum `StateFlow<TvPanelUiState>` üzerinden Android TV arayüzüne / foreground-service bildirimine yayınlanır.
- `EasyColabTvService`, Android 14 `dataSync` foreground service türü ve Android 15 `onTimeout(startId, fgsType)` kapanış yolu ile eklendi.
- `com.easycolab.tv.MainActivity` (saf `android.app.Activity` + klasik `View`) QR kodu, LAN IPv4 adreslerini ve canlı durum/telemetriyi gösterir; Android TV cihazlarında varsayılan ana ekran olarak açılır. Telefon ayarlarından da QR/LAN penceresi açılabilir.
- QR üretimi `com.google.zxing:core:3.5.4` saf JVM bağımlılığıyla yapılır; bu adım yeni native `.so` bağımlılığı eklemez.
- Android 15 ve `targetSdk 35` için `dataSync` foreground service arka planda toplam 24 saatte altı saat çalışabilir. Süre dolunca servis durdurulur; bu nedenle kesintisiz ve sınırsız arka plan çalışma garantisi yoktur.
- ZIP/XML/sözdizimi kontrolleri yapılmıştır. Android SDK/Gradle dağıtımı bu çalışma ortamında bulunmadığından APK derlemesi ve fiziksel cihaz/AVD uçtan uca testi henüz doğrulanmamıştır.


## 6. Arka Plan Güç Yönetimi Sertleştirmesi
- `EasyColabTvService` servis ömrü boyunca `PARTIAL_WAKE_LOCK` tutar; normal durdurma, servis başlangıç hatası, foreground-service timeout ve `onDestroy` yollarında kilitleri serbest bırakır.
- Wi-Fi'de API 29+ için `WIFI_MODE_FULL_LOW_LATENCY` ve ayrı `WIFI_MODE_FULL_HIGH_PERF` kilitleri istenir; API 28 ve altında yalnızca high-performance kilidi kullanılır. Android API belgelerine göre low-latency kilidi yalnızca AP bağlantısı, ekran açık ve uygulama ön planda iken etkilidir; arka plan kilidi ayrı bir istek olarak tutulur. Donanım/ROM desteği garanti değildir.
- Manifest `WAKE_LOCK`, `CHANGE_WIFI_STATE` ve `REQUEST_IGNORE_BATTERY_OPTIMIZATIONS` izinlerini içerir. TV ekranındaki pil ayarı düğmesi yalnızca sistem isteğini açar; kullanıcı muafiyeti kendisi onaylar.
- TV uygulaması `com.easycolab.tv.MainActivity` ve `:tv` sürecindeki `EasyColabTvService` ile çalışır; Compose, Material3, Media3 ve eski Studio/ViewModel kaynakları kaldırılmıştır. `applicationId` OAuth/uygulama verilerini korumak için `app.easycolab.studio` olarak tutulmuştur.
- Bu kilitler Android 15 `targetSdk 35` `dataSync` servisinin 24 saatlik penceredeki 6 saat arka plan kotasını aşmaz ve servis zaman aşımını engellemez.


## 7. Güncel Ultra-Hafif TV Yerleşimi
- Android projesinin tek etkin konumu `android_app_main/` dizinidir; önceki `android_app/` kopyası kaldırılmıştır.
- `app/src/main/java/com/easycolab/tv/` altında yalnızca altı Kotlin dosyası bulunur: `ColabNativeBridge.kt`, `LocalPanelServer.kt`, `ColabPanelBridge.kt`, `TvPanelServerHost.kt`, `EasyColabTvService.kt` ve `MainActivity.kt`.
- Uygulama arayüzü klasik Android `View` API'sini kullanır. `:tv` ayrı süreçte yalnızca headless servis/sunucu katmanı çalışır.
- APK içine kopyalanan tek uygulama asset'i `app/src/main/assets/panel.html` dosyasıdır; `app.py` artık APK asset'i değildir.
- Derleme/kurulum betikleri `android_app_main/build_android_apk.sh` ve `android_app_main/install_release_android.sh` konumundadır.
