# AlertSphere — Android App

Automatically protects unknown incoming calls: detects the caller is unknown
(call-screening role), switches to speaker when answered, streams mic audio to
the AlertSphere brain, and shows live fraud warnings on top of the call screen
— with no action needed from the user beyond answering the phone.

Supports Android 10 (API 29) through Android 15, tested code paths for both
the legacy `PhoneStateListener` (API 29-30) and `TelephonyCallback` (API 31+).

## What "automatic" actually means here

1. Any incoming call triggers `CallScreenService.onScreenCall()` — this fires
   for **every** call because the app holds `ROLE_CALL_SCREENING`, the same
   system role Truecaller and Google's own spam protection use. No user
   interaction required for this step; it runs the instant the phone rings.
2. The service checks the number against contacts. If unknown, it starts
   `ProtectionService` as a foreground service and arms call-state watching.
3. When the user answers (call state -> `OFFHOOK`), protection starts
   immediately: speakerphone on, microphone capture begins, the overlay
   appears, audio streams to the brain over WebSocket.
4. When the call ends (`IDLE`), everything tears down automatically.

The only manual step, ever, is completing the one-time setup wizard.

## Hardware you need

- **Two physical Android phones.** Emulators cannot hold the call-screening
  role reliably and have no real telephony radio — call state changes won't
  fire correctly. Phone A runs AlertSphere; Phone B (any phone, any number
  **not saved in Phone A's contacts**) places the test call.
- A laptop running the server (`server/`), on the **same Wi-Fi** as Phone A.

## Build & install

1. Open the `android/` folder in **Android Studio** (Hedgehog/2023.1 or
   newer). It will offer to generate the Gradle wrapper automatically on
   first sync — accept it. (No manual wrapper setup needed.)
2. Plug in Phone A via USB with USB debugging enabled, select it as the run
   target, press **Run**.
3. On first launch the app shows the **setup wizard** — walk through all 7
   items. Each has a button that opens the exact system settings page:
   - Microphone
   - Phone state & call control
   - Contacts
   - Notifications
   - **Caller ID & spam app role** — this is the critical one; without it,
     nothing else in this app can trigger automatically
   - Display over other apps (needed for the on-call warning banner)
   - Unrestricted battery (so the OS doesn't kill protection mid-call)

## Connect the app to the brain

1. Start the server on your laptop:
   `cd server && .venv/bin/uvicorn app.main:app --host 0.0.0.0 --port 8000`
2. Get the laptop's LAN IP: `ipconfig getifaddr en0` (macOS Wi-Fi) or
   `ip addr` (Linux).
3. On Phone A, open AlertSphere → Home → set **Analysis server** to
   `ws://<laptop-ip>:8000/ws/analyze`, e.g. `ws://192.168.1.5:8000/ws/analyze`.
4. Keep the app process alive at least once (open it, see the Home screen)
   so the URL is saved to `SharedPreferences` before the first real call —
   `ProtectionService` reads it from there, not from a running UI.

## OEM-specific steps (read this before testing — these are the #1 cause of
## "it didn't trigger automatically" on real hardware)

Stock Android and Pixel phones need nothing beyond the setup wizard. Other
OEM skins add their own background-process killers on top of Android's
standard rules, and the call-screening role alone doesn't exempt you from
those:

| OEM | Extra step required |
|---|---|
| **Xiaomi / Redmi (MIUI)** | Settings → Apps → AlertSphere → **Autostart** → enable. Also turn off "Battery saver" restrictions for the app. |
| **Vivo / iQOO (FuntouchOS)** | Settings → Battery → **High background app power consumption** → allow AlertSphere. Enable Autostart the same way as MIUI. |
| **Oppo / Realme (ColorOS)** | Settings → Battery → App battery management → set AlertSphere to **Allow background activity**. |
| **Samsung (One UI)** | Settings → Apps → AlertSphere → Battery → **Unrestricted**. Also check it isn't in "Sleeping apps" / "Deep sleeping apps". |

If you only test on a Pixel or stock-Android phone, you can skip this table.

## Verify it end-to-end (two phones)

1. Phone A: setup complete, server URL set, app not force-stopped.
2. Phone B: call Phone A from a number that is **not** in Phone A's contacts.
3. Let it ring, then answer on Phone A. You should see, within ~1 second:
   speakerphone kicks in, a slim status pill appears over the call screen.
4. On Phone B, read a scam script aloud, e.g.:
   *"I am calling from the Mumbai police cyber cell. A case has been
   registered against you. Do not tell anyone. Transfer money to the RBI
   safe account. Now read out the OTP you just received."*
5. Watch Phone A: the pill should turn amber then red within ~3 seconds of
   each red-flag line, ending with a banner naming the scam type (e.g.
   "FRAUD RISK · Digital Arrest scam") and an END CALL button.
6. Hang up from either side — the pill and banner should disappear and the
   foreground notification should clear within a second.

## Watching it live via logcat (recommended while testing)

```bash
adb logcat -s AlertSphere.Screen AlertSphere.Protect AlertSphere.WS
```

This shows, in order: the incoming call number and whether it was judged
known/unknown, when protection arms and starts, brain connection state, and
any capture/speaker errors — the fastest way to tell exactly where in the
pipeline something stalled if the overlay doesn't appear.

## Troubleshooting matrix

| Symptom | Likely cause | Fix |
|---|---|---|
| Nothing happens at all when Phone B calls | Call-screening role not granted, or app force-stopped | Re-open the setup wizard, confirm the role item is green; don't force-stop the app from Recents/App Info |
| Logcat shows `known=true` for an unknown number | Number normalization mismatch (e.g. `+91` prefix) in contacts | Save the test number in Phone A's contacts in the exact form it will call from, or delete it to guarantee "unknown" |
| `AlertSphere.Screen` logs "could not arm protection" | OEM blocked the background foreground-service start | Apply the OEM table above (Autostart / unrestricted battery) |
| Protection arms but never starts (no speaker/overlay) even after answering | Running Android 10/11 and the call-state listener didn't fire | Confirm you're on the latest build (this was the `TelephonyCallback` API-31 bug, now fixed with a `PhoneStateListener` fallback for API 29-30) |
| Overlay shows but stays green through an obvious scam script | Server unreachable — wrong IP, different Wi-Fi, or server not running | Check `AlertSphere.WS` logs for `error:`; verify `curl http://<ip>:8000/health` from the phone's browser |
| Speaker doesn't turn on, mic seems to hear only your own voice | OEM blocked programmatic speaker toggle | Tap the phone's own Speaker button manually — the pipeline still works, it just needs the manual tap for that one control |
| App killed mid-call, protection stops | Battery optimization still restricting the app | Re-check "Unrestricted battery" in the setup wizard; check the OEM table |

## Architecture (app side)

```
CallScreenService (ROLE_CALL_SCREENING)
        │  every incoming call, contact lookup
        │  unknown caller
        ▼
ProtectionService (foreground: microphone + phoneCall)
        ├─ call-state watcher: TelephonyCallback (API 31+) or
        │  PhoneStateListener (API 29-30) — both deliver the CURRENT
        │  state immediately on registration, so there's no race between
        │  "armed" and "already answered"
        ├─ OFFHOOK  -> speakerphone on, AudioRecord (16 kHz mono) starts,
        │              streams to the brain over WebSocket
        ├─ live analysis -> AlertOverlay: status pill + red banner + End Call
        └─ IDLE     -> full teardown, foreground service stops
```

One WebSocket protocol (`/ws/analyze`) serves the web demo, this app, and —
without any change to the AI core — a future telecom media-stream bridge;
only the audio source differs.
