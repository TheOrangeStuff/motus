# Changelog

## v0.3.0

- **Scan this car** (Codes tab): about a minute of read-only questions to find everything the car can report: every standard reading, the car's own self-test results (catalyst, EVAP, O2 sensors, misfire counts on newer cars), vehicle info, Toyota extended data, and Mazda engine/transmission data. The report uploads to your server; download it from the dashboard's Garage page. The VIN is never included.

## v0.2.1

- **What's new**: the app shows these release notes once after each update, and keeps the full list under Settings → About.

## v0.2.0

- **Claude summaries** (server, optional): set `ANTHROPIC_API_KEY` to get weekly and monthly summaries per vehicle, plus single-drive summaries on request. New **Insights** page and a "Summarize this drive" button on trip pages. Only per-trip summary numbers are sent (no GPS, VIN, MAC, names, notes or station names); "Preview what's sent" shows the exact text. Daily request cap, model/effort settings.
- Unraid template: Anthropic API key, units, time zone and summary settings.

## v0.1.2

- Appearance settings: **Wallpaper colours** (Material You dynamic colour, Android 12+) and **Pure black background** (OLED black). They can be combined.

## v0.1.1

- Fix: the paired adapter never showed up and Connect stayed greyed out, because Bluetooth permission was only requested when tapping Connect. The app now asks when the Drive tab opens, has an "Allow Bluetooth access" button, and refreshes the list when you come back from pairing in Settings.
- The OBD adapter is picked automatically when it's the only one that looks like one.
- The Drive tab says why Connect is disabled (no vehicle, no permission, no adapter).
- Location (GPS, for the trip map) is requested together with Bluetooth when the Drive tab opens, with an "Allow location" button if it was refused.
- Removed the demo adapter option.

## v0.1.0

First release.

- App: connect to an ELM327 Bluetooth adapter, live gauges and charts, automatic trip recording on engine start/stop, GPS track, offline queue with live upload, trouble codes (read, clear with confirmation, readiness monitors), fill-up/repair/maintenance/note log, demo adapter.
- Server: accounts (admin-managed), shared vehicles, live dashboard over WebSocket, trip pages with charts and maps, trends (battery, fuel trims, economy, catalyst, warm-up, idle, weekly distance) with repair markers, any-value-over-time explorer, 90-day raw retention with per-minute rollups.
