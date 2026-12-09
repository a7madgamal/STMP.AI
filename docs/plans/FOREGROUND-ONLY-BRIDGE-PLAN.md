# The bridge only answers while the app is in the foreground

Reported 2026-12-09 on a new **Honor** phone, working fine on the previous **Samsung**:

> *"it only fucking works when the app is in the foreground"*

That is a different defect from everything else in this week's investigation, and it explains the
symptoms that made the transport look broken: a request from the tailnet succeeds while the app is
open (that was the one 34-second "success"), and either hangs or resets once the app is backgrounded.

## What the evidence already rules out

- **Not the transport.** `tun0` bound, MagicDNS resolves, TCP completes, the app's own probe passes.
- **Not the gate.** `/help` is gate-exempt and was answered while the app was foregrounded.
- **Not "slow".** I misread the one success as latency. Under this bug the timing is a function of
  whether the service is alive, not of response time.

## Two candidate mechanisms, and they are distinguishable

### A. The service is being destroyed on backgrounding
`onDestroy` calls `server?.stop(); server = null`. If something stops the service when the app
leaves the foreground, the socket goes with it — the exact shape reported.

Who could be doing it:
- `stopSelf()` from a path taken after the Activity pauses (the start ladder, the watchdog's
  give-up branch, `onTimeout`).
- **Android 15's `specialUse` FGS timeout.** The service declares `specialUse` with a
  `PROPERTY_SPECIAL_USE_FGS_SUBTYPE` justification. The build already overrides `onTimeout` and
  logs `onTimeout: system requires stop` — so if THIS is the cause, the log will say so, and the
  override is already there to record it.
- An OEM battery manager doing what Honor/Huawei call "app launch management": killing or freezing
  a background service it decides is not user-visible. Samsung's equivalent is well known for
  being more permissive by default.

### B. The process is alive but frozen
Honor/Huawei aggressive doze can freeze the entire app process when it is not visible. The service
is not destroyed (so `onDestroy` never logs), the foreground notification may even remain, but no
thread runs — so accepted connections get no reply. This is the more likely of the two **precisely
because the app is not crashing and the notification stays**: a frozen process is not a dead one.

A and B produce nearly identical caller-facing behaviour and **different log lines**, which is why
step 1 below is a measurement, not a fix.

## Step 1 — decide A vs B from the phone, not from theory

One observation, already possible with 0.58.5's logging:

1. With the bridge running, note the last log line.
2. Background the app (home button, not swipe).
3. Send one request from this host: `GET /help` with a 15 s cap.
4. Return to the app and read the log.

| What the log shows | Mechanism |
|---|---|
| `service onDestroy` (and possibly `onTimeout: system requires stop`) | **A** — service killed |
| Nothing new; my `http:` line absent; notification still present | **B** — process frozen |
| `http: GET /help …` present but no reply reached me | a THIRD thing: the request arrived and the reply was lost — reopen the investigation |

That also gives us the honest answer to "why only Honor": if it's B, it's the OEM freezer; if A, it's
the platform's FGS rules or an early `stopSelf`, and both are things the app can defend against.

## Step 2 — the defences, in order of what they buy

These are additive and each is independently justified; none of them "fixes" the others.

1. **Never stop the server on `onDestroy` unless the user asked.**
   Today `onDestroy` is the one place that tears down the socket. A service destroyed by the system
   while the user still wants the bridge up should leave a *restartable* state, not a dead one.
   `START_STICKY` is already returned, so the platform restarts the service — but only if the stop
   was not a `stopSelf()`. Audit every `stopSelf()` and make each one name its reason in the log.

2. **A Wi-Fi/VPN wake lock for the bridge duration.**
   The service already has a `WifiManager.WifiLock` field; confirm it is acquired for as long as the
   server runs and re-acquired after a rebind. A frozen CPU is what makes B invisible.

3. **Request exemption from battery optimisation, at the right moment.**
   `REQUEST_IGNORE_BATTERY_OPTIMIZATIONS` is already declared. The app should ASK once, when the
   user first turns the server on — with a card explaining that a bridge that must answer 24/7 cannot
   be optimised away. On Honor this single setting is the difference between working and not.

4. **Tell the human which of the three is in force.** The home screen already names the gap
   (`draw-over-apps is off`, etc.). It should also name **"battery optimisation is not exempted —
   the bridge may stop when the app is closed"** when that is true, because that is exactly the
   state this phone is in and nothing said so.

5. **OEM guidance, as data not prose.** `/help` and the home remedy row should carry the one
   sentence per OEM that actually fixes it: Honor/Huawei *Settings → Battery → App launch → STMP →
   Manage manually, allow Auto-launch / Secondary launch / Run in background*; Xiaomi/Redmi
   *Autostart + no battery saver*; Samsung *never sleeping apps*. A bridge that dies on one OEM and
   not another is a settings problem before it is a code problem, and the app can say so.

## Step 3 — tests, once A vs B is known

Whichever it is, the pinning tests are about the *state machine*, not the OEM:

1. `BridgeLifecycleTest` (pure, on a service-lifecycle model): a service destroyed WITHOUT a
   user stop must come back `START_STICKY` with the socket startable; a user stop must not.
2. Every `stopSelf()` call site logs its reason with a stable code — a source-scan test, the
   `CredentialScreenShapeTest` technique, so a future `stopSelf()` cannot sneak in unnamed.
3. The home remedy row names battery optimisation when it is not exempted — pure, on the same
   `ServerStatus`/gap mechanism the attention title already uses.

## What this plan deliberately does not do

- **No "always on" hack that keeps the screen awake.** The phone sleeping is legitimate; the fix is a
  service that survives sleep, not a screen that never turns off.
- **No promise that OEM settings are unnecessary.** Point 5 is honest that on Honor the fix may be a
  setting the user must change. Pretending otherwise would ship a "fix" that a freezer undoes.
