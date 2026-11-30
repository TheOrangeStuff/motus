# Mōtus

Live car data from a Bluetooth OBD2 adapter, saved to your own server and charted over time.

- **Android app** (`android/`): connects to an ELM327 adapter (e.g. Veepeak), shows live gauges and charts, reads/clears trouble codes, records every drive (with GPS) and streams it to the server. Works offline: everything is queued on the phone and uploaded when there's signal.
- **Server** (`server/`): Kotlin/Ktor + SQLite in one Docker container. Multiple user accounts, shared household garage, live dashboard, trip pages with maps, and long-term trends (battery health, fuel trims, catalyst, warm-up, fuel economy) with repair/maintenance markers.
- **Shared** (`shared/`): OBD2/ELM327 parsing, PID definitions and trip metrics used by both.

## How it records

1. Tap **Connect** in the app. It talks to the adapter and waits in standby.
2. When the engine starts, a trip begins automatically. The 30 s before it (resting battery voltage and the cranking dip) is included.
3. Every second the app queues a batch and uploads it; the dashboard's **Live** page updates as it arrives.
4. Two minutes after the engine stops, the trip ends. The server computes a summary (distance, estimated economy, battery, fuel trims by idle/cruise/load, warm-up time, catalyst switching ratio).
5. After 10 minutes in standby the app disconnects on its own.

Trouble codes are read on every connect; a log entry is added whenever they change.

## Server on Unraid

1. On the Unraid console, fetch the template:
   ```sh
   wget -O /boot/config/plugins/dockerMan/templates-user/my-motus.xml \
     https://raw.githubusercontent.com/TheOrangeStuff/motus/main/unraid/motus.xml
   ```
2. **Docker → Add Container → Template: motus**. Set an admin password (8+ characters) and apply.
3. **Nginx Proxy Manager → Proxy Hosts → Add**: your domain (e.g. `motus.example.com`), forward to `http://<unraid-ip>:8080`, turn on **Websockets Support** (needed for the live view) and **Block Common Exploits**; on the SSL tab request a Let's Encrypt certificate and enable **Force SSL**.
4. Open your domain in a browser, sign in, and add other drivers under **Account**.

**Updating:** each release publishes `ghcr.io/theorangestuff/motus-server:latest`. In Unraid's Docker tab click **Check for Updates**, then **apply update**.

**Backups:** everything lives in `/mnt/user/appdata/motus/motus.db` (SQLite). Back up the folder with the container stopped, or use `sqlite3 motus.db ".backup copy.db"` while it runs.

### Settings (environment variables)

| Variable | Default | Meaning |
|---|---|---|
| `MOTUS_ADMIN_USER` / `MOTUS_ADMIN_PASSWORD` | `admin` / random (printed in the log) | First admin account; only used when there are no users |
| `MOTUS_RAW_RETENTION_DAYS` | `90` | Full-detail samples kept this long, then rolled into per-minute averages |
| `MOTUS_DATA_DIR` | `/data` | Database location |
| `MOTUS_PORT` | `8080` | HTTP port |

## App

Install with [Obtainium](https://github.com/ImranR98/Obtainium): **Add app** → `https://github.com/TheOrangeStuff/motus`. It picks up the APK from each GitHub Release.

First run:
1. Pair the adapter in **Android Settings → Connected devices → Pair new device** (PIN is usually `1234`).
2. Sign in with your server address and account.
3. Pick the vehicle and the adapter on the **Drive** tab and tap **Connect**. The **Demo adapter** simulates a 2004 Corolla, built from that car's real responses, for trying things out without the car.

Newer cars (CAN, e.g. the CX-30) report their VIN, so the app recognises which car it's plugged into and fills in the VIN on the server. Older cars are matched by the adapter that lives in them.

## Development

On the arm64 build VM: `source env.sh`, then use `gw` (a `./gradlew` wrapper that passes the arm64 aapt2).

```sh
gw :shared:test :server:test :android:testDebugUnitTest   # tests
gw :android:assembleDebug                                  # debug APK (net.motus.app.debug, installs alongside release)
MOTUS_SKIP_ANDROID=1 ./gradlew :server:run                  # server on :8080, data in /data (set MOTUS_DATA_DIR)
```

### Releasing

1. Bump `motus.version` and `motus.versionCode` in `gradle.properties` and add a `## vX.Y.Z` section to `CHANGELOG.md`.
2. Commit, then `git tag vX.Y.Z && git push --tags`.
3. GitHub Actions builds the signed APK (GitHub Release) and the multi-arch server image (ghcr.io).

The APK signing key is in the repo secrets `MOTUS_KEYSTORE_B64` and `MOTUS_KEYSTORE_PASSWORD`. **Every release must be signed with the same key** or Android refuses the update; keep the backup of `motus-release.jks` safe.

## Licence

MIT. Bundles [uPlot](https://github.com/leeoniya/uPlot) (MIT) and [Leaflet](https://leafletjs.com) (BSD-2-Clause); map tiles © OpenStreetMap contributors.
