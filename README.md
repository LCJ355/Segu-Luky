# Segu-Luky V-2.42s

Independent Android safety prototype for accident validation, designed to coexist
with InterCOM-Luky. It keeps its own package (`com.intercom.segluky`) and signing
key; InterCOM is a separate app reached only through its exported bridge (see
[InterCOM bridge](#intercom-bridge)).

## Safety scope

- Uses a wake-up motion sensor when available (so it keeps working with the screen
  off), the gravity sensor for the fall attitude, the gyroscope only while a
  candidate or countdown needs it, and the platform GPS provider.
- A single strong hit arms a 15 s **fall candidate**. The countdown starts only
  when the gravity tracker confirms a sustained crash tilt (55 degrees for 4 s),
  when a hit at 20 km/h or more leaves the phone perfectly still through the whole
  window, or when two strong hits arrive inside the 1.2 s shake window after a
  dip. With `CAIDA / ORIENTACION` disabled, every configured strong hit starts the
  countdown immediately.
- The candidate wakes the screen and asks GPS for 2 s fixes so the rider can see
  and cancel the event. A candidate aborts when the phone returns upright, when
  GPS reports 30 km/h or more, or when the 15 s window expires while moving.
- **External rollover sensor (WT9011DCL-BT50, BLE).** An IMU on the chassis or
  seat uses the sensor's own attitude angles (same axes as WitMotion) against
  a reference learned with the bike upright, without combining the two axes:
  angle Y is lateral lean (`-left/+right`) and angle X is fore/aft pitch
  (`+nose-down/-tail-down`); the raw accelerometer is not used for tilt.
  Lateral lean beyond ±50° (adjustable 35-50) for 5 s opens the same
  countdown and the full SOS protocol. Cabeceo/pitch has its own
  `UMBRAL CABECEO` slider (adjustable 25-50; 50 by default): exceeding it in
  either direction only shows the `CABECEO PELIGROSO` alert, with no countdown
  and no SOS. The rollover condition is independent and non-exclusive: it does
  not replace `CAIDA / ORIENTACION`, the phone impacts, voice or the manual
  SOS, and it never duplicates a countdown. The two bars beside the SOS button
  show the X bar (lateral lean, sensor angle Y) across the full width above it
  (centre arrow moving left/right with WitMotion's sign: negative left,
  positive right, no inversion). The X value sits below its bar, aligned to
  the left. The Y bar (cabeceo, sensor angle X) rises from the right side of
  the SOS until it touches the right end of the X bar, with its value at its
  foot, towards the left, and its centre arrow moves up/down. Both bars are
  colour-banded from the centre: green 0-15°, yellow 15-20°, orange 20-25°,
  red 25° to each axis's threshold; the arrow and value take the current zone
  colour. They keep faint marks at the maximum and minimum angle since
  calibration, with a thin white 5 s progress line. The arrow and marks sit
  outside the strip: X arrow and marks above; Y arrow and marks to the left.
  The bars and values are hidden while the WT9011 is not connected, leaving
  the SOS button centred. When the X/cabeceo threshold is exceeded, the home
  panel shows a red `CABECEO PELIGROSO` badge below the bars; nothing else is
  triggered. In MOTO, the
  sensor is linked as soon as the home screen opens (no `MONITOR ON` needed) and
  the panel beside `MODO` shows its internal temperature (register `0x40`,
  polled over BLE) and its own magnetic heading (Z angle in 9-axis mode). If
  the link is lost, the app keeps retrying periodically (2 s, 5 s, 10 s and then
  every 30 s) only while `MONITOR ON` or `SOS ON` is active; with both off the
  MOTO preview can connect once but does not retry, and reconnecting
  recalibrates automatically.
### Ride profile (X axis + GPS speed)

With `TIPO DE VEHICULO` set to MOTO, a `PERFIL INCLINACIÓN DEL RECORRIDO` button
appears below `MODO` even when the WT9011 is not connected, and the `Recorridos`
entry in the info menu also opens the local ride history without the sensor.
Saved rides stay in `recorridos/` and are always viewable. Recording still
requires the WT9011 connected and calibrated: without it `GRABAR RECORRIDO` is
disabled with the reason shown. The
recording is manual (GRABAR / DETENER), aggregates the lateral lean angle to
2 Hz (the WT9011 sensor angle Y, same as WitMotion: negative left, positive
right), and requests GPS at 1 Hz only while recording. The detail screen shows a speed x
lean chart with signed lean (0 in the centre, X negative above and positive
below) and pitch (screen Y, positive above and negative below),
the same colour bands as the bars, a dashed second pitch/cabeceo line (screen Y axis,
same ±30° scale: green 0-10°, yellow 10-20°, red 20°+), a thin blue speed line
with an auto-adjusting right scale (intermediate values in km/h) and pinch zoom,
plus the left/right balance and summary. The detail screen also offers
`VER EN GOOGLE MAPS` when the ride has start and end GPS
coordinates (saved while recording with GPS active); the button opens Google
Maps directions between both points. Older rides without coordinates keep it
disabled with an explanatory note.
Stops below 3 km/h do not enter the profile. Each ride leaves a CSV in the app's
private folder and a summary JSON for the list; the CSV can be shared manually.
If a countdown completes and the SOS starts notifying, the ride keeps recording
for 30 more seconds and then closes itself; cancelling the countdown leaves the
ride running. It only stops the recording: monitoring, the SOS and the location
follow-up continue.
There is no cloud, account or automatic upload. This profile does not change the
55 degree rollover threshold or the SOS path.

- The hit threshold is **not** the slider value alone: `AdaptiveSensitivity`
  learns each device's rest noise, normal riding level and measured sample rate,
  and derives an effective threshold that is always shown on screen. A short
  window (`ADAPT.` auto 1/2/3 min) follows the current road and a long profile
  refines itself with usage. See [docs/SENSIBILIDAD.md](docs/SENSIBILIDAD.md).
- A peak only counts after re-arming (0.6x the threshold) and at least 250 ms
  apart, so the rebound of a single hit is no longer read as a deliberate shake.
- **Jerk incremental:** from 20 km/h (with a speed fix of 10 s or less) a sharp
  change in acceleration can add up to 0.35 g to a near-threshold hit. Below
  20 km/h it is ignored, and it can never trigger an SOS by itself.
- `PROBAR GOLPE` runs a 15 s shake test that says whether the phone would have
  fired, without recording files and without notifying anyone.
- The screen only wakes for a fall candidate, a countdown or an SOS; a simple
  bump no longer lights the display.
- GPS speed and signal never gate a configured impact. They refine the report and
  the map link. Missing GPS is neutral and the last valid fix is retained.
- A degraded SOS never stays without a location: if the alert goes out while no
  fix is fresh, a 15-minute follow-up (`SosLocationFollowUp`) resends the new
  map link on its own as soon as the phone gets a position through SMS and the
  Telegram bot, and offers a one-tap WhatsApp/t.me notification. Repeat updates
  need 50 m of movement and one minute, up to five per alert.
- Long-press on the visible controls confirms a pending event. There is no
  two-finger gesture, in-app or global, in this build.
- Optional voice trigger: saying AYUDA or SOCORRO starts the countdown while the
  monitor is active, even with the screen off. It can be enabled before or after
  starting the monitor.
- **This build performs real emergency actions.** Once `FUNCIONALIDAD SOS` is
  enabled and contacts are configured, a completed countdown sends SMS when
  enabled, queues WhatsApp messages, and calls contacts in order. Verify the
  configured contacts before enabling it.

## Configuracion

The gear opens an index with four blocks and their live status; each block shows
only its own settings and a `‹ CONFIGURACION` header to go back (the system back
button goes up one level, not straight to the home screen).

- **Sensores**: starts with **TIPO DE VEHICULO** (`MOVIL` / `COCHE` / `MOTO`). Each profile keeps
  its own level, averaging window, voice and fall switches, and shows only its own cards: `MOVIL`
  everything as before; `COCHE` starts at 4,5 g, keeps fall/orientation for rollovers and carries the
  `ENLACE CON EL COCHE` card for the OBDII link; `MOTO` keeps `MODO MOTO`, voice and the
  WT9011 rollover sensor. Choosing `Bolsillo` turns `CAIDA / ORIENTACION` on automatically; the other
  mounts leave the current value untouched, and the switch remains editable. Switching needs the
  monitor stopped. Then the sensitivity slider with its
  0..7 scale, the `ADAPT.` averaging window, `PICO/EFECTIVO/SUGERIDO`, `PROBAR GOLPE`, fall/orientation
  confirmation, voice trigger and diagnostics
  (device profile, reset learning, optional CSV/ZIP recording). It also carries the
  **SENSOR DE VUELCO (WT9011DCL-BT50)** card with BT scan/connect, calibration,
  live attitude angles X/Y/Z in degrees (no g accelerometer readings), the
  rollover threshold slider (35-50 degrees; 50 by default), a separate
  `UMBRAL CABECEO` slider (25-50 degrees; 50 by default) that only shows the
  `CABECEO PELIGROSO` alert, and its own enable switch. On the home card only the
  `SENSIBILIDAD A LOS GOLPES = x,x g` label and a read-only `T. PROMEDIO` row (AUTO/1/2/3; in AUTO both AUTO and the applied minute number are green, and that number blinks three times whenever AUTO changes the window).
- **Contactos SOS**: contact list in call order, editor, and the map-link note.
- **Canales de salida SOS**: auto WhatsApp (with its two
  permissions), Telegram bot, automatic SMS and the INTERCOM voice notice. The SOS master switch now lives on the home screen as `S O S ON/OFF`.
- **Permisos sistema**: exact alarms, accessibility/overlay and the state of
  notifications, location, microphone, calls and SMS with a shortcut to the app
  settings.

## Info menu

- The top bar groups the **Ajuste**, **Sensores** and **Informacion** icons on the
  left, each inside an orange ring, with `Segu-Luky` (26 sp) and the `V-1.xxs`
  label aligned on the same baseline at the right.
- The `(i)` icon opens the Segu-Luky dialog with **Buscar actualizacion**,
  **Como usar**, **Privacidad**, **Verificar instalacion**, **Historial**,
  **Sugerencias**, **Compartir** and **Creditos**. Each row carries its own vector
  icon in a tinted 34 dp circle, copied from RUTAS-MOTERAS. **Verificar
  instalacion** prints the SHA-256 of the signing certificate of the installed
  APK so it can be compared with the published fingerprint without a PC; the
  permission inventory, network endpoints and the Play Protect explanation are in
  [docs/SEGURIDAD.md](docs/SEGURIDAD.md).
- `UpdateChecker` reads `releases/latest` from the public GitHub repository on
  `Dispatchers.IO`, with 6 s timeouts and an unconditional `disconnect()`. When a
  release exists it compares tags part by part and links the attached APK; if the
  repository only has tags (no release) it falls back to `releases` and then
  `tags`, and when there is really nothing published it says so and offers the
  releases page instead of a download link.
- **Sugerencias** can copy a short device report (version, model, Android,
  sensitivity, monitor state). It never contains contacts, the bot token or the
  location.

## Delivery pipeline

A completed countdown leaves a persisted dispatch (`WHATSAPP` -> `CALLS`) that
survives process death. A watchdog alarm retries a stuck WhatsApp queue, the
accessibility service advances every terminal head, and the service resumes a
pending dispatch on restart. Call escalation waits for the current call to end
before placing the next one; an answered call is inferred from a connected call
lasting at least 3 s, and a call is never interrupted before 5 minutes. Exact
alarm permission is requested so the SOS finish and call timeout are punctual.

## Build

```text
gradlew.bat testDebugUnitTest
gradlew.bat lintDebug
gradlew.bat assembleDebug
```

The debug APK is generated at `app/build/outputs/apk/debug/app-debug.apk`.

The current build and the two previous ones are archived in `APK´s/` as
`Segu-Luky-<version>.apk` with their R8 mappings. The current build is
`Segu-Luky-2.42s.apk`.

The latest GitHub release is `V-2.42s` with `Segu-Luky-2.42s.apk` attached.
Older versions remain as git tags; their APKs and mappings were retired from
the tree (their hashes are in `APK´s/HISTORICO-RETIRADO.txt`) and remain in the
git history. The public releases page only lists the current one.
**Buscar actualizacion** reads the GitHub API and compares against the highest
published release/tag:

```text
gh release create V-2.42s "APK´s/Segu-Luky-2.42s.apk" --title "Segu-Luky V-2.42s" --notes "..."
```

The published APK carries **no personal data**: contacts, phone numbers, the bot
key and the position live only in the phone's `SharedPreferences` (the app
declares `allowBackup="false"`). Before uploading, check the file itself:

```text
powershell -File tools/comprobar-apk.ps1 -Apk "APK´s/Segu-Luky-2.42s.apk"
```

It fails if the package contains anything that is not code, resources or
signatures, if it finds Spanish phone numbers, Telegram bot tokens, coordinate
pairs or the names passed in `-Nombres`, or if the signature does not match
`docs/SIGNING.md`.

## Safe device test

1. Install the debug APK without uninstalling InterCOM-Luky.
2. **Disable `FUNCIONALIDAD SOS` before testing.** The countdown then runs without
   calling or messaging anyone.
3. Grant location and notification permissions. GPS is optional: without it the
   monitor still detects impacts but the map link is unavailable.
4. Start monitoring and confirm the persistent notification appears.
5. Long-press the `S O S` control to start the real 30-second countdown.
6. Cancel the countdown and inspect the recent event log.
7. With the WT9011 connected and calibrated upright, tilt the bike laterally
   past the rollover threshold (either side) and hold it for 5 s. With
   `FUNCIONALIDAD SOS` still disabled, verify that the countdown opens once,
   the X/Y arrows and labels turn amber/red, and cancel it. Then set the bike
   upright for 3 s to re-arm. Tilt the bike in cabeceo/culeo (sensor angle X)
   past its own threshold and verify that `CABECEO PELIGROSO` appears without a
   countdown; return below the threshold minus hysteresis to clear it.
8. Re-enable `FUNCIONALIDAD SOS` only when the contacts are verified. There is no
   debug-only simulation of the contact protocol.

The two-finger gesture (two fingers anywhere on screen) was removed: on some
OPPO/ColorOS builds its accessibility input filter left the whole screen
unresponsive to touch, and the in-app variant was removed as well so the only
manual paths stay explicit. SOS is triggered by the in-app `S O S` control, the
shake sensor and the voice keyword.

## Battery notes

- Routine GPS is requested every 20 s or 25 m; it switches to 2 s during a
  candidate, countdown or validation.
- A stationary last fix remains usable for the map link for up to 5 minutes.
- Persisted state is only written when phase, event, timers or meaningful movement
  change; the location wall clock is coalesced into 15 s buckets.
- The monitoring heartbeat is 5 s; the countdown heartbeat is 100 ms.
- The gyroscope is only registered during candidate/validation.
- Speed only caps high-rate sampling: at <=10 km/h or without a fresh speed the
  sample rate stays at 50 Hz or below; detection is never turned off.
- Calibration flushes the CSV every 5 s.

## InterCOM bridge

InterCOM-Luky (`com.intercom.lukymoto`) exposes a read-only `ContentProvider`
that Segu-Luky uses to reach the riders' group:

- `content://com.intercom.lukymoto.bridge/status` → one row with `active`,
  `group`, `peers` and `version`. `active=1` means the intercom service is
  running and can broadcast; it does not require an open group.
- `call("notice", text)` → broadcasts `Posible accidente de motorista` over both
  WebRTC (data channel `notice`) and the INTERCOM WiFi (UDP type `6`). Returns
  `sent`, `peers` and the echoed notice text.

The three-state indicator in `Configuracion` (the INTERCOM-LUKY card, right above
`CONTACTOS SOS`) reads that provider every 5 s: grey = not installed, orange =
installed but the intercom is off, green = installed and running. In green the
SOS notice reaches the other riders; in orange or grey it does not sound
anywhere. The SOS countdown triggers the same notice once it completes. Contract
details live in `Instrucciones/INTEROPERABILIDAD-SEGU-INTERCOM.txt`.

See `CHANGELOG.md` for this version's changes and `Instrucciones/Estado.txt` for
the full release log. The package is `com.intercom.segluky`.
