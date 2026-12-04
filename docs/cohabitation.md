# Cohabitation mode (attach, read-only)

TuxWheel can display the telemetry of a wheel that is **already connected by another
app on the same phone** (EUC World, DarknessBot, the OEM app) without interfering with
that app. This is the "attach" / cohabitation mode.

## Mechanism

- On Android, the BLE stack maintains **one single ACL link per peripheral**, shared by
  every app on the phone. If another app already owns the link, a
  `connectGatt` towards the remembered MAC address **attaches** this client to the
  existing link. The attach uses a **background connect** (`autoConnect = true`, see
  `EucBleClient.setConnectInBackground`): a direct connect needs the peripheral to
  advertise, which a wheel connected to another app typically does not. No advertising
  is needed and the wheel sees nothing.
- Characteristic **notifications are fanned out** by the stack to every subscribed
  client, so TuxWheel receives the same telemetry frames through the regular
  [euc_ble_library](https://github.com/Tritbool/euc_ble_library) pipeline. Only the
  connection layer differs: the `BluetoothDevice` is obtained from the remembered
  address (`BluetoothAdapter.getRemoteDevice`) instead of a scan result, then handed
  to the library's normal connect path (`connectExternalDevice`). Parsing is
  unchanged.
- The wheel's MAC is persisted for every wheel ever connected (`My wheels`, see
  `AppConfig.rememberedWheels`), which is what makes the attach possible.

Implementation: the attach lifecycle lives in
`io.github.tuxwheel.ble.AttachSessionStateMachine` (pure state machine, unit-tested);
`BleSessionViewModel.attachToWheel` wires it to the connection layer.

## How it is activated

There is **no global setting**: the attach entry points are always available.

1. `My wheels` → the eye icon on a wheel row (*Se lier (lecture seule)*), or
2. `My wheels` → wheel options → *Se lier (lecture seule)*, or
3. the wheel screen (*Se lier à une roue déjà connectée par une autre app*) when no
   wheel is connected, or
4. **automatically**, as a fallback: when a direct connection towards a single
   remembered wheel fails (the wheel does not advertise — typically because another
   app of this phone already owns the link), TuxWheel automatically tries one attach
   towards that wheel — including connection attempts made by the black box
   (background session) service, which then records the telemetry read-only. A
   successful fallback is announced like any attach ("Cohabitation active : lecture
   seule…"), and a failed one surfaces the original connection error. Wheels blocked
   by the black box manual-disconnect policy are never attached by the fallback.

The attach attempt runs as a background connect with a 15-second window: if the link
cannot be joined (wheel off, or owned by another *device*), the attempt ends with the
status-133 message below instead of retrying silently.

Every phase is explicitly visible: a snackbar and a dashboard label announce the
attach attempt ("Cohabitation : liaison à la roue en cours…"), a snackbar confirms an
established attach ("Cohabitation active : lecture seule…"), the dashboard shows the
"· cohabitation" badge while attached, the wheel screen shows the mode status, and a
failed attach surfaces the message below.

## Absolute rule: read-only

While attached, **TuxWheel never writes any register except the notification CCCD**
(the `setCharacteristicNotification` + CCCD `0x0001` write performed by
euc_ble_library when subscribing; writing the CCCD is harmless and idempotent even if
the main app already enabled it). No settings, no alarms, no horn/headlight, no
calibration writes: `BleSessionViewModel.sendCommand` refuses every command while
`attachMode` is active, and write-capable UI (lock, speed limiter, connect beep,
stored-PIN replay) is disabled. The UI shows the label
"Mode cohabitation : lecture seule, l'app principale garde le contrôle" and the
dashboard shows a "cohabitation" badge, so the user knows the displayed alarms are
**read** from the wheel and still **managed by the main app**.

## Errors

- **Status 133** (attach attempt dies before the link comes up): the wheel is not
  advertising and no link exists on this phone — i.e. it is connected to another
  **device** (not another app of this phone). TuxWheel reports:
  "Roue introuvable. Elle est probablement connectée à un autre appareil (pas une
  autre app de CE téléphone)." The library's reconnect retries are stopped; the user
  can retry the attach or connect normally.
- **The main app closes the link** (`STATE_DISCONNECTED` after having been attached):
  TuxWheel offers to take over with a normal (link-owner) connection.

## Limits

- Read-only: no wheel settings or commands while attached.
- The attach only works if the other app runs **on the same phone**; a wheel bonded to
  another phone/device cannot be attached (status 133-style failure above).
- Wheels whose protocol needs writes to obtain telemetry (e.g. polling-only protocols)
  will not stream data while attached, since TuxWheel refuses writes.
- No extra background scanning is performed by this mode; it reuses the remembered
  address and the existing scan flows only.
- iOS shares nothing with this Android code path; the equivalent there is
  `CBCCentralManager.connect(peripheral)` on a persistent peripheral, which the
  system reattaches to the existing link.

## Logging

Attach events are traced in the existing diagnostic (black box) log via Timber INFO:
attach start with address, attach duration (time to attach), attached duration on link
loss, and status-133-shaped failures with their duration.
