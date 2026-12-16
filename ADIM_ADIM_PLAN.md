# EasyColab Android TV — Adım Adım Uygulama Planı

Bu plan, `NOTLAR.md` ve `android_tv_plan.md` içindeki doğrulanmış uç noktalar, kullanıcı kararları ve `panel.html` istemci sözleşmesi esas alınarak çıkarılmıştır.

---

## Adım 1 — `panel.html` Doğrulaması, Asset Yerleşimi ve Yerel HTTP Sunucu İskeleti ✅ Tamamlandı
**Hedef:** İstemci arayüzünü (`panel.html`) hatasız hale getirmek, Android varlık dizinine yerleştirmek ve saf JVM/Kotlin yerel HTTP sunucu iskeletini kurmak.

- [x] `panel.html` sonundaki kaldırılmış Kumanda sekmesi kalıntısı (`post("/api/tv", ...)` ve fazladan `};`) temizlendi; `node --check` ile JavaScript sözdizimi doğrulandı.
- [x] `panel.html` demo modundaki `/api/wake` davranışı `T4` ve `CPU` seçimlerini ayrı işleyecek şekilde güncellendi.
- [x] `android_tv_plan.md` içindeki "CPU seçeneği kaldırılmış" tutarsızlığı `NOTLAR.md` kararına (`GPUS = ["T4", "CPU"]`) göre düzeltildi.
- [x] Güncel `panel.html`, `android_app_main/app/src/main/assets/panel.html` konumuna kopyalandı.
- [x] `android_app_main/app/src/main/java/com/easycolab/tv/LocalPanelServer.kt` içinde `GET /` (`assets/panel.html`) ve tüm `/api/*` sözleşme uç noktalarını yönlendiren saf JVM `NanoHTTPD` sunucu iskeleti oluşturuldu.

---

## Adım 2 — `/api/*` Uç Noktalarının `ColabNativeBridge.kt` ile Bağlanması ✅ Uygulandı
**Hedef:** `LocalPanelServer.PanelBridge` arayüzünü `ColabNativeBridge.kt` ve uygulama durum yöneticisiyle bağlamak.

- [x] **Durum ve günlükler:** `GET /api/status` (oturum, GPU, telemetri, Drive durumu), `GET /api/logs?since=N`, `GET /api/events?since=N` kuyruklarının yazılması.
- [x] **Oturum ve OAuth:**
  - `GET /api/oauth/start` → `generateAuthSession` PKCE URL'si döndürme.
  - `POST /api/oauth/code` → `exchangeAuthCode` + `fetchUserEmail` çalıştırma.
  - `POST /api/wake` → `T4` seçiliyse `variant=GPU&accelerator=T4`, `CPU` seçiliyse `variant=GPU` ve `accelerator` parametreleri olmadan `/tun/m/assign` çağırma.
  - `POST /api/disconnect` → aktif endpoint için `/tun/m/unassign/{endpoint}` çağırma.

---

## Adım 3 — Jupyter WebSocket (`executeCodeOnKernel`) Genişletmeleri ✅ Uygulandı
**Hedef:** Hücre çalıştırma, durdurma, yeniden başlatma ve etkileşimli girdi/dosya isteklerini desteklemek.

- [x] `executeCodeOnKernel` içinde `allow_stdin = true` gönderimi ve `input_request` geldiğinde `/api/events` kuyruğuna `need` (`kind: "input"`) olayı basılması; `POST /api/input` ile `input_reply` gönderilmesi.
- [x] `execute_result` ve `display_data` (`text/plain`, `text/html`, `image/png`, `image/jpeg`) çıktılarının `/api/events` kuyruğuna (`result` / `display`) aktarılması.
- [x] `POST /api/interrupt` (`POST /api/kernels/{id}/interrupt`) ve `POST /api/restart` (`POST /api/kernels/{id}/restart`) uç noktalarının bağlanması.
- [x] Çekirdek açılışında `google.colab.files.upload()` shim'i enjekte edilerek dosya isteklerinin `need` (`kind: "upload"`) olayına yönlendirilmesi.

---

## Adım 4 — Gerçek Google Drive Bağlama ve Dosya Yükleme Akışı ✅ Uygulandı
**Hedef:** Gerçek `MyDrive` kökünü bağlamak ve telefondan yüklenen dosyaları Colab çalışma alanına aktarmak.

- [x] `saveCustomOAuthJson` ile kullanıcıya ait Google Cloud OAuth Client JSON'u üzerinden tam `https://www.googleapis.com/auth/drive` kapsamının etkinleştirilmesi.
- [x] `POST /api/drive/mount` ve açılış sonrası otomatik bağlamada `rclone mount easycolab_gdrive: /content/drive/MyDrive` ile kök dizinin bağlanması (opsiyonel olarak Colab yerel `drive.mount` desteği).
- [x] `POST /api/upload?req=ID&name=AD` ile gelen ham dosya gövdesinin `PUT /api/contents/content/{dosya}` üzerinden `/content/` altına yazılması; Drive bağlıysa `/content/drive/MyDrive/` altına da kopyalanması ve `POST /api/upload/done?req=ID[&cancel=1]` ile `needdone` olayının tetiklenmesi.

---

## Adım 5 — Arka Plan Telemetrisi, Android 14 Foreground Service ve TV Arayüzü ✅ Uygulandı
**Hedef:** Ana çekirdeği bloklamadan telemetri toplamak, TV bağlantı ekranını sunmak ve kullanıcı arka plana geçse de panel servisini çalışır tutmak. Android 15 / targetSdk 35 için dataSync süre sınırı nedeniyle sınırsız kesintisiz çalışma garanti edilmez.

- [x] Ayrı bir hafif yardımcı çekirdek üzerinden periyodik `nvidia-smi`, `/proc/meminfo` ve `shutil.disk_usage('/content')` okunarak `/api/status` içindeki `vram`, `ram`, `disk` alanlarının beslenmesi.
- [x] `AndroidManifest.xml` içine `FOREGROUND_SERVICE` ve `FOREGROUND_SERVICE_DATA_SYNC` izinlerinin, `foregroundServiceType="dataSync"` servis tanımının eklenmesi. Android 15’te targetSdk 35 için dataSync türü toplam 24 saatte 6 saat arka plan süresiyle sınırlıdır; `onTimeout(startId, fgsType)` içinde servis kapatılır.
- [x] TV ekranında `http://<TV-IP>:<PORT>` adresi ve QR kod gösteriminin eklenmesi (opsiyonel `LEANBACK_LAUNCHER`).
- [ ] Fiziksel `armeabi-v7a` Android 14 cihazda / AVD üzerinde uçtan uca bağlantı, T4/CPU, dosya yükleme ve notebook senaryolarının çalıştırılması (cihaz testi bekliyor).

### Adım 5.1 — Arka Plan Güç Yönetimi Sertleştirmesi ✅ Uygulandı
- [x] `EasyColabTvService` servis ömrü boyunca `PARTIAL_WAKE_LOCK` alır; stop, startup error, timeout ve `onDestroy` yollarında serbest bırakır.
- [x] Wi-Fi için API 29+ düşük gecikme kilidi ve ayrı arka plan/high-performance kilidi; eski Android sürümlerinde high-performance kilidi kullanılır. Kilitler servis kapanışında bırakılır.
- [x] Manifest'e `WAKE_LOCK`, `CHANGE_WIFI_STATE` ve kullanıcı başlatmalı pil optimizasyonu istisnası için `REQUEST_IGNORE_BATTERY_OPTIMIZATIONS` eklendi.
- [x] `TvConnectScreen` kaldırıldı; `MainActivity` saf `android.app.Activity` + klasik `View` kullanır. Compose/Material3/Media3 ve eski Studio/ViewModel kaynakları projeden çıkarıldı. Headless `EasyColabTvService`, manifestte `android:process=":tv"` ile ayrı süreçte çalışır.
- [x] TV ekranına pil optimizasyonu ayar kısayolu eklendi; izin/istisna kullanıcı onayına bırakılır.
- [ ] Gerçek Android TV / Android 14 `armeabi-v7a` cihazında ekran kapalı, Wi-Fi uyku ve yeniden başlatma senaryoları test edilecek.

**Sınırlar:** WakeLock/WifiLock ağ sürekliliği garantisi vermez. Wi-Fi düşük gecikme kilidi ekran açık ve uygulama ön plandayken etkilidir; arka plan kilidi ayrıca istenir. Donanım ve üretici ROM'u bu istekleri yok sayabilir. Android 15 `targetSdk 35` `dataSync` arka plan kotası değişmez.


## Güncel Mimari Notu
- Tek Android proje dizini `android_app_main/` olarak bırakıldı; eski ayrı `android_app/` kopyası ve Studio Compose kaynakları silindi.
- Paket kimliği `app.easycolab.studio` korunurken Kotlin namespace `com.easycolab.tv` olarak ayrıldı.
- Bu ZIP'te önceki sürümden bir release keystore bulunmuyor. İlk release derlemesinde otomatik oluşturulan keystore, önceki APK'nın imza anahtarıyla aynı olmak zorunda değildir; cihazda yüklü eski uygulamanın üzerine güncelleme yapılacaksa önceki `.signing/easycolab_release.jks` ve `keystore.properties` dosyaları korunup `android_app_main/.signing/` altına konmalıdır.
