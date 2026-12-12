# Volume Sync

Selaraskan volume media antara peranti Android. Turunkan volume pada satu telefon,
telefon lain dalam **bilik** yang sama turut turun.

```
  Android A ──wss──┐
                   ├── Cloudflare Tunnel ──> relay Rust (host ini)
  Android B ──wss──┘        volume-sync.wanzul-hosting.com
```

* **App Android** — Kotlin, OkHttp WebSocket, foreground service, APK release di-minify (R8).
* **Relay** — Rust + tokio, ~0.5 MB RSS, antrian terhad, tiada storage.
* **Tunnel** — cloudflared (tunnel bernama), jadi tiada port terbuka di router.

## Muat turun

Lihat [Releases](https://github.com/wzul/volume-sync/releases):

| Fail | Saiz | Nota |
| --- | --- | --- |
| `VolumeSync-1.0.0-release.apk` | ~1.8 MB | **R8 minified + resource shrink**, ditandatangani |
| `VolumeSync-1.0.0-debug.apk` | ~6 MB | untuk debug sahaja (id app berakhir `.debug`) |

Relay demo (hidup di host ini): `wss://volume-sync.wanzul-hosting.com/`
Semak: `curl https://volume-sync.wanzul-hosting.com/`

> URL demo bergantung pada host ini. Untuk kegunaan sendiri, jalankan relay +
> tunnel anda (lihat bawah) dan masukkan URL anda dalam app.

## Guna

1. Install APK pada 2+ peranti Android (Android 8.0+).
2. Buka app. Medan **Alamat WebSocket** sudah diisi dengan relay lalai.
3. Letakkan **kod bilik** yang sama pada semua peranti, cth. `AB12`.
4. Tekan **Sambung** pada setiap peranti.
5. Ubah volume (butang fizikal atau slider) pada satu peranti — peranti lain ikut.

Tip:

* Benarkan notifikasi (Android 13+) supaya service latar belakang kekal.
* Matikan battery optimization untuk app ini jika penyegerakan terhenti semasa skrin mati.
* Jika “Jangan Ganggu” aktif, Android mungkin menyekat perubahan volume.
* Kod bilik ialah satu-satunya “kunci”. Sesiapa yang tahu kod + URL boleh menyertai.

## Relay Rust

```bash
cd relay
cargo build --release
PORT=8765 ./target/release/volume-sync-relay
```

Ciri reka bentuk untuk memori rendah:

* `#[tokio::main(worker_threads = 2)]` — 2 worker thread sahaja.
* Setiap klien: satu antrian `mpsc` **terhad 64 mesej**; klien lambat digugurkan.
* Mesej maksimum 16 KiB, idle 90 s ditutup, ping setiap 25 s.
* Maks 32 peranti/bilik, 5000 bilik, tiada sejarah/storage.
* Ukuran RSS ketika ujian: **~0.5 MB** (binary 671 KB, `opt-level = "s"`, LTO, strip).

Health check (HTTP biasa pada port yang sama):

```bash
curl -s localhost:8765/
# {"service":"volume-sync-relay","version":"1.0.0","uptime_secs":12,"rooms":0,"clients":0,...}
```

## Tunnel + systemd (host ini)

Fail sebenar yang digunakan ada dalam `deploy/`:

```bash
sudo cp deploy/volume-sync-relay.service /etc/systemd/system/
sudo cp deploy/volume-sync-tunnel.service /etc/systemd/system/
sudo cp deploy/cloudflared-volume-sync.yml /etc/cloudflared/volume-sync.yml
sudo systemctl daemon-reload
sudo systemctl enable --now volume-sync-relay volume-sync-tunnel
curl -s localhost:8765/                       # relay
curl -s https://volume-sync.wanzul-hosting.com/  # melalui tunnel
```

Tunnel bernama disediakan sekali sahaja:

```bash
cloudflared tunnel create volume-sync
cloudflared tunnel route dns --overwrite-dns volume-sync volume-sync.wanzul-hosting.com
```

Untuk URL kekal pada domain sendiri, tukar `hostname` dalam
`/etc/cloudflared/volume-sync.yml` dan jalankan `route dns` sekali.

### Tunnel pantas tanpa akaun

```bash
./scripts/serve.sh
```

Skrip memulakan relay + `cloudflared tunnel --url`, kemudian mencetak URL
`https://xxx.trycloudflare.com`. Tukar kepada `wss://` dalam app. URL bertukar
setiap kali tunnel dimulakan semula.

## Bina APK

```bash
cd android
./gradlew :app:assembleDebug :app:assembleRelease
# atau, dengan URL relay tersuai:
./gradlew :app:assembleRelease -PrelayUrl=wss://relay-anda.example.com/
./scripts/build-apk.sh          # salin ke dist/ dengan nama yang kemas
```

* Release: `minifyEnabled = true` + `shrinkResources = true` (R8).
* `android/keystore.properties` + `android/keystore/volumesync-release.jks` disertakan
  **untuk demo sahaja** supaya APK boleh dibina semula. Jangan guna kunci ini untuk
  aplikasi sebenar dan jangan simpan kunci produksi dalam repo awam.
* `android/local.properties` (sdk.dir) tidak di-commit.

## Protokol

WebSocket teks, satu JSON per frame:

| Arah | Mesej |
| --- | --- |
| C→S | `{"type":"join","room":"AB12","name":"Pixel 7"}` |
| C→S | `{"type":"volume","pct":40}` |
| C→S | `{"type":"ping"}` |
| S→C | `{"type":"joined","room":"AB12","peers":2,"name":"Pixel 7"}` |
| S→C | `{"type":"peers","count":3}` |
| S→C | `{"type":"volume","from":"Pixel 7","pct":40}` |
| S→C | `{"type":"pong"}` |
| S→C | `{"type":"error","message":"..."}` |

Volume dihantar sebagai **peratus** (0–100) supaya peranti dengan bilangan langkah
berbeza tetap selari. Penghantar tidak menerima gema sendiri. App “menyekat” observer
selama 900 ms selepas menerima perubahan jauh untuk mengelakkan gelung.

## Ujian

```bash
cargo build --release --manifest-path relay/Cargo.toml
node scripts/test-relay.mjs                                    # relay tempatan
node scripts/test-relay.mjs wss://volume-sync.wanzul-hosting.com/   # melalui tunnel
```

Ujian menyemak: bilik berasingan tidak bercampur, penghantar tiada gema,
pengiraan peer, validasi kod bilik/volume, dan health check.

## Had

* Semua peranti mesti dalam **bilik yang sama** (kod) — tiada akaun/pengguna.
* Relay demo tiada pengesahan; sesiapa yang tahu URL + kod boleh menyertai.
* Perubahan volume daripada app lain boleh dilaporkan (observer peringkat sistem).
* Android 15 mengehadkan service `dataSync` kepada ~6 jam sehari; buka app semula
  untuk menyambung semula jika perlu.

## Lesen

MIT — lihat [LICENSE](LICENSE).
