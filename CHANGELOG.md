# Changelog

## v0.5.0

- **Starts by itself**: Mōtus now watches in the background and starts recording when the engine starts. About once a minute it connects to your adapter for a moment and reads the battery voltage. Above 13.2 V the alternator is charging, which means the engine is running. Plugging in the charger, connecting to the car's stereo or unlocking the phone triggers a check right away. Turn it off under Settings → Auto-start. Allow background use there too, so Android doesn't pause it.
- **Permissions are required now**: the app won't continue until Bluetooth (Nearby devices) and location "all the time" are allowed, and Bluetooth and location are switched on. Every drive gets a GPS track, including drives that start by themselves.
- **Maintenance reminders**: a notification when an oil change, tire pressure check, rotation, filter and so on is due or coming up. Set up the schedule on the dashboard's new Maintenance page.
- Dashboard **Maintenance** page: start from a suggested schedule and edit any item (every X miles and/or months). "Done" logs the service. Logging a Service entry of the same kind, here or in the app, also counts as done. The nav shows how many items are due.
- **Odometer tracking**: enter the odometer in the Garage and Mōtus adds every recorded trip to it. The Garage shows when the reading was last confirmed and how many miles were added since. Drives the app missed aren't counted, so it can drift. A reading logged with any entry, or reported by the car, also counts.
- **Trips**: change a trip's driver or car on its page. On the Trips table, change the driver and delete trips right in the list. Click any column header to sort.
- **Users**: everyone can see the user list. Admins can edit usernames, display names, admin rights and passwords. Passwords are stored one-way, so nobody can look one up. Admins set a new one instead, and **Generate** makes a strong one to pass on.
- The Log form only shows the fields for the chosen type. For example, a Note no longer shows "Filled to full".
- The dashboard uses US units by default (mi, mph, °F, mpg, psi).
- Chart legends show short coloured lines instead of hollow boxes.
- Fix: saving a vehicle in the Garage showed the page twice.
- Fix: "Any value over time" text was crowded against the dropdowns.

## v0.4.0

- **Clear selected codes**: tick the codes to clear. Newer (CAN) cars like the CX-30 are asked to clear just those; if the car refuses, you're offered "clear all" instead. Older cars like the 2004 Corolla can only clear everything at once, and the app says so.
- **Every clear is logged** with what you asked to clear, what actually went, what's still there, the freeze frame and the readiness monitors, all saved before clearing.
- **Freeze frame** on the Codes tab: the car's snapshot of RPM, speed, temperatures and fuel trims when the code set.
- **Comeback watch**: if a cleared code returns, the log says how many days later.
- **Inspection ready**: after a clear, the log notes when every readiness monitor is complete again.
- **Codes gone**: if codes disappear without Mōtus (a shop, a battery disconnect, or the car erasing them), that's logged too.
- Newer cars show distance and engine time since codes were last cleared, from the car's own counters.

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
