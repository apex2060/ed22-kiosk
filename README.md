# Little Explorer

An Android kiosk app that locks a device to a full-screen browser starting at
**https://us.ed22.org/mobile?headless=true**. It gives ed22.org pages a `window.kiosk` JavaScript API for
system information and device features, can report every page visit to
**https://us.ed22.org/me/history** (currently turned off), and hides a PIN-protected Parent Menu (and, behind it, the Service Menu) behind
**4 quick taps in the bottom-left corner**. Navigation is the system navigation bar (Back and
Home).

## Contents

- [Installing on a device](#installing-on-a-device)
- [The Service Menu](#the-service-menu)
- [The Parent Menu](#the-parent-menu)
- [Navigation](#navigation)
- [Browsing and history reporting](#browsing-and-history-reporting)
- [The `kiosk.*` JavaScript API](#the-kiosk-javascript-api)
- [Device account and policy](#device-account-and-policy)
- [Automatic updates](#automatic-updates)
- [Building](#building)
- [Configuration](#configuration)

## Installing on a device

The app works best as **device owner**, which is what locks the home button to the kiosk, blocks recent apps,
the notification shade, safe mode and factory reset. Android only allows a device owner to
be set on a device with **no accounts on it**, so start from a fresh or factory-reset device.

### Option A: QR code (recommended, no computer)

1. **Factory reset** the device (or start from a new one).
2. On the first **Welcome** screen, **tap the same spot 6 times**. A QR scanner opens. On
   Android 8 it first asks for Wi-Fi so it can download a QR reader.
3. **Connect to Wi-Fi** if asked. The QR code contains no Wi-Fi details.
4. **Scan the setup QR code** (`ed22-kiosk-setup.png`). The device downloads the latest
   Little Explorer from GitHub Releases, checks its signing certificate, and makes it **device owner**.
   Accept the prompts. There is no Google account step.
5. When setup ends, Little Explorer opens. **Set the Service PIN**, and the device locks into the kiosk.

The setup QR code holds this JSON (regenerate the PNG with any QR tool if it changes):

```json
{
  "android.app.extra.PROVISIONING_DEVICE_ADMIN_COMPONENT_NAME": "org.ed22.kiosk/org.ed22.kiosk.KioskAdminReceiver",
  "android.app.extra.PROVISIONING_DEVICE_ADMIN_PACKAGE_DOWNLOAD_LOCATION": "https://github.com/apex2060/ed22-kiosk/releases/latest/download/ed22-kiosk.apk",
  "android.app.extra.PROVISIONING_DEVICE_ADMIN_SIGNATURE_CHECKSUM": "ILFyjcgmHcFg9CHLTyLMxhj1B2ibjEVc39h9gBUuxUk",
  "android.app.extra.PROVISIONING_LEAVE_ALL_SYSTEM_APPS_ENABLED": true,
  "android.app.extra.PROVISIONING_SKIP_ENCRYPTION": true
}
```

It uses the signing **certificate** checksum and the release's fixed-name `ed22-kiosk.apk`
asset, so the same QR code keeps working for every future build signed with the same key.
If the device was already set up (it has an account or has finished setup), tapping 6 times
does nothing: factory reset it first.

### Option B: adb

1. **Factory reset** the device (or start from a new one). During setup, connect to Wi-Fi
   but **skip signing in to a Google account**.
2. Turn on **Developer options** (Settings › About › tap *Build number* 7 times), then turn on
   **USB debugging**.
3. Connect the device to a computer with [adb](https://developer.android.com/tools/releases/platform-tools)
   and install the app:
   ```sh
   adb install ed22-kiosk.apk
   ```
4. Make the app device owner:
   ```sh
   adb shell dpm set-device-owner org.ed22.kiosk/.KioskAdminReceiver
   ```
   It should print `Success: Device owner set to package org.ed22.kiosk`. If it says there are
   already accounts or users on the device, remove them (or factory reset) and try again.
5. Open **Little Explorer**. Set the Service PIN (4 to 8 digits). The device locks into the kiosk
   and opens https://us.ed22.org/mobile?headless=true.
6. (Optional) Leave USB debugging on so you can push updates with adb later. Kids can't reach
   Settings from the kiosk, so it is safe to keep.

After this the kiosk starts on every boot, acts as the home screen, and keeps the screen on
while charging.

### Updating

Kiosks update themselves (see [Automatic updates](#automatic-updates)). To update one by hand:

```sh
adb install -r ed22-kiosk.apk
```

Updates must be signed with the same key as the installed app (see [Building](#building)), and
must have a higher `versionCode`.

### Without device owner

If you skip step 4 the app still runs, but it is just a full-screen browser: the home and
recents buttons will leave it. The PIN screen shows a warning in that case.

## The Service Menu

Tap the **bottom-left corner 4 times within 3 seconds** (the target is about 80 dp square) to open the
Parent Menu PIN prompt, enter a single **0** and tap Unlock (no wrong-guess strike), then enter the Service PIN
(the PIN set on the tablet, formerly "parent PIN") to get:

| Option | What it does |
| --- | --- |
| Web filter paused — no connection to the filter | Shown only while the web filter has fallen back (see Web filter). Explains that the tablet stayed online without the filter and switches back by itself. |
| Exit kiosk mode | Unlocks the device and goes to the normal home screen. Opening Little Explorer again, or restarting, locks it again. |
| House of Learning: end visit now | Shown only during a visit. Ends the visiting family's session and returns to Quick Connect. Keeps the tablet's house registration. |
| House of Learning device: On / Off | A flag stored on this tablet (it survives ending a visit and Account › Sign out). On signs out any personal account and makes this a House of Learning device. Off leaves the house list until you register it again. |
| Register this tablet | Shown when House of Learning is on but the tablet is not yet registered to a house. Enter the 8-character code from the house Devices tab. The parent PIN is checked only on the tablet and is never sent. |
| Wi-Fi | Joins or turns Wi-Fi on from inside the kiosk. Shown only after the parent PIN. |
| Open Wi-Fi settings | Exits kiosk mode and opens Wi-Fi settings. |
| Reload start page | Goes back to https://us.ed22.org/mobile?headless=true. |
| Change Service PIN | Sets a new Service PIN. |
| Updates | Shows the installed version, the last update check and its result, with a **Check for updates now** button. |
| Account | Shows the signed-in Firebase uid, the device doc id, the listener status (including errors such as `PERMISSION_DENIED`), the apps allowed right now and the web filter mode, with a **Sign out** button. Sign out does not turn off House of Learning. |
| Remove kiosk lock | Removes device-owner status so the app can be uninstalled. Locking again needs a factory reset. |

## The Parent Menu

Tap the **bottom-left corner 4 times within 3 seconds** (locked or unlocked; taps still reach the page, so the
gesture never blocks the site), or on the lock screen tap the **Wi-Fi** button, then **Parent Menu**, and enter the parent's ed22.org PIN
(`profile/{uid}.pin`, set in /me Personal Settings; checked like `verifyParentPin`, with the same wrong-guess
lockout). It has only **Wi-Fi**, **Reload start page**, **Account** and **Updates** (the same actions as the
Service Menu items). If no profile PIN is set, or it can't be read right now (offline), the Service PIN opens it. Entering a single **0** and
pressing Unlock (no wrong-guess strike) switches to the Service PIN prompt, which opens the Service Menu (the only way to it).

Allowed apps are listed and opened by the ed22 page itself (the /mobile header apps icon) through `kiosk.apps.list()` / `kiosk.apps.launch()`.

Five wrong PINs in a row lock the prompt for 60 seconds.

### Setting up Google Play

Normally Play can't sign in: the lockdown forbids adding accounts and never lets Google Play services into
lock task. There is no Parent menu item and no native prompt. `/mobile` or `/me` opens a short window
through `kiosk.play` or `policy.command` (typically after the page's own parent PIN):

- **API (on the tablet):** `kiosk.play.open({minutes})` (default 15, clamped to 1–60), `kiosk.play.close()`,
  `kiosk.play.status()` which returns `{open, deadline, remainingMs}` (`deadline` / `remainingMs` are `null`
  when closed). `kiosk.on('play', fn)` fires with that status when the window opens or locks again.
- **Remote (`status.features` has `'playWindow'`):** `policy.command` `{id: '<epoch ms>', type: 'playWindow',
  minutes?: n}` opens (default 15, max 60). `{type: 'playWindow', minutes: 0}` or `{type: 'playWindowClose'}`
  closes. Same 2-minute / `locked` / once-per-id rules as `openApp`. The tablet acks with `status.remote`
  `{id, ok, why, at}`. `status.play` is `{open, deadline, remainingMs}` (`deadline` / `remainingMs` are 0
  when closed).
- **While open:** only `no_modify_accounts` and `no_config_credentials` are cleared (every other restriction
  stays), `com.google.android.gms`, `com.google.android.gsf` and `com.android.vending` are added to the
  lock-task list, and the foreign-screen reclaim leaves exactly those three packages alone. Google Play
  opens at once. Use an Ed22 family/kids Google account, not a personal one. A child's ordinary
  `kiosk.apps.launch('com.android.vending')` is unchanged and does not open this window.
- **House tablets:** only the explorer-doc `playWindow` command (HOL manager) lifts the kiosk *before*
  looking for Play. Hidden apps are shown again, every launchable app is allowed in lock task, the two
  account restrictions are cleared, and the web filter is paused. Device owner stays. `kiosk.play.open`
  on the page bridge keeps the narrower window above. If Play is missing, or the window ends (close
  command, deadline, return to Little Explorer, reboot), those restrictions are put back. Family tablets
  keep the narrower window above.
- **It locks again** when the parent comes back to Little Explorer (Home, Back, or recents — there is no
  on-screen countdown; Home is the Done button), when `kiosk.play.close()` or a close command runs, when
  the deadline is reached (stored on the device, an alarm fires at it, and the watchdog checks once a
  minute), when a Parent menu pause (Exit kiosk mode, Wi-Fi settings) starts, and on a reboot (the window
  never survives a restart; the account restrictions are put back at boot). Closing is idempotent and the
  stored window is cleared first, so a failure applying the policy still leaves it closed. Accounts already
  added stay on the tablet.

### 22 Web bridge

22 Web for Android (`org.ed22.web22`) has no sign-in of its own. It uses this kiosk's session through
`Web22Provider` (`content://org.ed22.kiosk.web22`, `ContentProvider.call()` only):

| Method | In | Out |
| --- | --- | --- |
| `status` | | `{signedIn, studentId}`: the child using the tablet (`""` = parent mode or signed out) |
| `putDay` | `{studentId, date: 'YYYY-MM-DD', doc: '{"at": ISO, "installId": "...", "entry": {...}, "messages": [...]}'}` | `{result: ok\|denied\|error, reason}` |

- **Who may call:** refused (`SecurityException`) unless the calling uid (Binder, never a name the caller sends) is a listed package
  signed with its pinned cert (22 Text's `1f2cdf9b…4cda` is listed; listed certs are also pinned for `kiosk.install`) **or** signed
  with an Ed22 key (`AppBridgePlan.ED22_CERTS`: Little Explorer `20b1728d…`, 22 Web `a6062fd8…`, 22 Text `1f2cdf9b…`, TV Remote
  `731057fb…`; Ed22 apps do not share one key). `status`, `putDay` and `putUnread` stay for listed apps (22 Text); `verifyParentPin` is open to any
  Ed22-key app with no listing, so a new Ed22 app can use it with no kiosk change.
- **`request`** (v1, any Ed22-signed app, every type, no access table; `BridgeRequest`): `getCurrentChild`, `getToolInstance`, `sendCommand`,
  `getCommandResult`, `getTvStatus`, `setToolFlag`. **`sendCommand`** (AE-21, Ryan t824u) is also how the TV Remote's child screen presses
  the TV's keys: `command {type:'key', keys:['DPAD_UP']}`, `volume {delta|mute}`, `media {action:'toggle'}`, `home` go to the TV doc's
  `command` field exactly as /me does (as the parent; a TV the parent only controls through a share goes through tvShare `tv.write`, with
  just the fields tvShare accepts for that type). **`getTvStatus {target}`** returns a fixed part of the TV doc's `status` (`lastSeen`, `window
  {open, until}`, `keyService {paired}`, `volume`, `volumeFixed`, `muted`, `screenOn`, `appVersion`, `nowPlaying`, `childSession`, `remote`).
  **`leTrack`** (CA-12): a tool instance (`students/{sid}/team/portfolio/tools/app:<pkg>`) with
  `leTrack: false` is a tool Little Explorer does not time: the tablet's own screen time in that app no longer counts against its limit
  (it is still recorded); other slots (a TV, via `elsewhere`) still count. Absent / true = timed as before. The tool sets it itself:
  `request setToolFlag {name:'leTrack', value:false}` (own `app:<callerPackage>` instance, current child only; contract and parent-owned
  fields such as `tv`, `usage`, `progress` are refused). The tablet re-reads the flag (`ToolTrack`) when the child or policy changes.
- **`verifyParentPin`** `{pin}` -> `{result: ok|wrong|locked|no_pin|error, lockedForMs}`: is this the signed-in parent's **profile PIN**
  (Firestore `profile/{uid}.pin`, project homeschool-express, the PIN set in /me Personal Settings; a Number or a digit string,
  4 digits, leading zeros restored)? The check stays inside the kiosk (`ProfilePinCheck`): it reads the doc with its own Firebase
  session (the explorerAuth custom token is minted for the parent's uid, and rules let a uid read its own `profile/{uid}`),
  compares in constant time and answers only the result. The PIN is never returned, logged or stored by the kiosk code (the
  Firestore SDK's own local cache is the only copy). `no_pin` = nothing to check against (nobody signed in, no profile PIN, the
  account can't read it, e.g. a HOL tablet): the app uses its own fallback. `error` = a PIN exists but couldn't be read now
  (offline, timeout): try again. Wrong guesses: 5 in a row lock it for 1, 2, 4, 8, max 15 min, a counter of its own (not the
  Parent Menu's); a lockout in force answers `locked` before anything is read. A missing, empty or over-64-character PIN is `wrong`
  without a strike. The Parent Menu PIN (`PinStore`) is not used.
- **`putUnread`** `{count, sender?}` -> `{result: ok}` (22 Text only): the current unread SMS/MMS
  count, and optionally the latest sender's display name (never a message body). The kiosk stores
  it and draws its own tappable banner (Ed22 blue, hidden at 0, opens Messages) on the home page and
  over the lock cover. The status bar stays disabled (`setStatusBarDisabled(true)`); lock-task still
  excludes notifications. On SDK 33+ the kiosk grants `POST_NOTIFICATIONS` to `org.ed22.text22` only
  when that package is installed and signed with its pinned cert, so notifications work if a parent
  pauses the kiosk (the status bar comes back then).
- **Step 1, the day row (team-visible):** `students/{studentId}/team/portfolio/activity/{docPrefix}:{date}` (22 Text:
  `22text:{date}`), one transaction (read the whole doc, set with merge). New doc: `v, studentId, kind:'progress', source,
  planId, title, subject, tags, at, by, byRole:'system', href, date`. Every write: `dedupeKey: 'tool:app:{pkg}:{date}'`,
  `source: {addon, ref:{date, toolId:'app:{pkg}'}}`, `installs.{installId}` (+ `updatedAt`), `summary` + `metrics` rolled
  from every install (`AppBridgePlan.roll`: numeric `installs.*.metrics` summed, `count` = the tool's count key, no names;
  golden vectors in `app/src/test/resources/app-bridge-roll-vectors.json`, shared with the Ed22-side node test), `at`
  (latest), `updatedOn`. The entry keeps only `platform, appVersion, metrics` (numbers) and well-formed `flags`
  `[{msgId, at, kind: text|picture, why, ref}]` (max 200, newest first): no names, numbers or text reach the team.
- **Step 2, the details (createdBy parent only):** for a tool with `messagesPath` (22 Text: `private/22text/messages`), one
  batch `set` (full replace) of each `students/{studentId}/private/22text/messages/{installId}_{logSeq}` (at most 400 per call;
  each must be this student, day and install; `at` becomes a Timestamp; `by`, `updatedOn` and `expireAt` = `at` + 45 days
  (Timestamp, for the Firestore TTL policy; day rows never get it) added). A refused batch
  (`permission_denied`) answers `denied` `not_creator`: the day row is already written. This is every batch until the
  `students/{sid}/private` createdBy-only rule is deployed; 22 Text holds those messages and retries once a day.
- **Sizes (UTF-8 bytes):** a wire over 700,000 bytes or over 400 messages is `denied` `too_large`. The merged day row is capped
  at 800,000 bytes inside the transaction (`denied` `too_large`). Firestore `INVALID_ARGUMENT` is also `denied`. No size failure is retried.
- **No pixels:** any wire containing `data:<type>/`, `blob:` or `;base64,` is `denied` (`pixels`), for every bridge app, messages included.
- **permission_denied on the day row** (the device's parent isn't on that child's team) is `denied`: the app doesn't retry, so that day is not reported.
- **Default SMS app (`SmsRole` / `SmsRolePlan`):** with a verified 22 Text installed, the kiosk (device owner) makes it the default
  SMS app and, only once Android confirms the role, hides the stock SMS apps (and the previous role holder). If 22 Text is missing,
  unverified or the role change fails, nothing is hidden and earlier-hidden apps are shown again. Runs on policy apply, after an
  app install and with each status report; reported as `status.sms {ok, why, default, hidden}`.

### Installing other apps

Little Explorer can install another app from an https APK link, silently, as device owner, with the same
PackageInstaller session the self-updater uses. Two ways in, sharing one code path (`AppInstall` / `AppInstallPlan`).
**Approval and authentication happen on the Ed22 side**; the kiosk does not prompt for a PIN or require the parent view.

- **Page (on the tablet):** `kiosk.install(url, {sha256?, package?, versionCode?, certSha256?})` (or
  `kiosk.apps.install({url, ...})`), from any trusted ed22.org page (the bridge's normal origin check).
- **Remote:** `policy.command` `{id: '<epoch ms>', type: 'installApp', url, sha256?, package?, versionCode?, certSha256?}`
  (`status.features` has `'installApp'`). 2-minute freshness, run once per id, and it also runs while `locked` (it opens
  nothing). The final result is also written to `status.remote` `{id, ok, why, at}`.

Checks: `url` must be https (redirects stay https, max 200 MB); `sha256`, `package`, `versionCode` and `certSha256` are
checked **only when given** (sha256 of the file; package name and versionCode read from the APK; `certSha256` = SHA-256 of
the signing certificate, keytool `A6:06:…` style accepted). Always: the device must be device owner, one install at a time,
`com.apex2060.softphone` and `org.ed22.kiosk` are never installed, updated or downgraded this way (by request or by what
the APK turns out to be), a package listed in `AppInstallPlan.PINNED_CERTS` (currently `org.ed22.web22`) must be signed
by its pinned certificate, and an APK older than the installed version is refused (same version = `installed` with why
`Already installed`). Android itself also refuses an update signed with a different key.

Progress is the payload `{id, at, phase, ok, why, package, versionCode, source}` (`source` = `remote` | `page`; `package`
and `versionCode` are filled in from the APK at `verify`), returned by `install()` / `kiosk.installStatus()`, sent as
`kiosk.on('appInstall', fn)` on every change, and written to `status.appInstall` (kept until the next install). Phases:
`download`, `verify`, `install`, `installed`, `failed`. A flow still running after 15 minutes is reported as `failed`
(`The install was interrupted; start it again`). After a successful install the app appears in `status.installedApps`
with the same status write. The kiosk never writes `policy`, so allowing the new app for children stays with /me
(`policy.allowedApps`).


## House of Learning

A tablet with **House of Learning device** turned on is registered to a house with a pairing code,
not a personal `/me` account. Visitors use Quick Connect. The house sees the child's name and what
they have open, not screenshots. Ending a visit wipes the visitor's web session and reloads Quick
Connect; it does not sign the tablet out of the house or clear the Parent Menu toggle.

### Parent-phone sign-in

A house tablet lists `'holLogin'` on the explorer doc's top-level `features`. Family tablets ignore `holLogin`.
The command is top-level only: `{id, type: 'holLogin', loginId, at}`. The custom token is not in the command.
The tablet claims it with its hol-device token, keeps it in memory, and emits `kiosk.on('holLogin', {loginId})` with no token.
Only the top frame of `/mobile` may call `kiosk.hol.takeLogin()` (once) or `kiosk.hol.loginResult(loginId, ok, why)`.
An untaken token expires after 30 seconds. If `/mobile` takes it and never answers, the login fails after 20 seconds.
`kiosk.hol.setVisit` accepts `reserveId`. A `holLogout` is ignored only when both reserve ids exist and differ. If either id is missing, logout ends the current visit. A logout with no `reserveId` still ends the current visit. An ignored scoped logout is not passed to the page as `policy.command`.
Visit end deletes top-level `session` only when that session belongs to the visit that ended, and not while a login is in flight.

### Remote camera photo

A house manager can ask an idle house tablet for **one** still photo. Family tablets ignore this.
The command is the explorer doc's top-level `command` (not `policy.command`, and not the page bridge):

```js
{id: '<epoch ms>', type: 'cameraPhoto', camera: 'front'|'back', put: '<signed PUT URL>', putExpiresAt: <epoch ms>}
```

- Listed as `'cameraPhoto'` on the house doc's top-level `features` only while Android CAMERA is granted.
  As device owner the kiosk already grants CAMERA silently (`KioskPolicy.AUTO_GRANT`). If permission is
  later lost, `cameraPhoto` is removed from `features` (the list is rewritten, not `arrayUnion`'d).
- `id` must be epoch ms, at most 60 seconds old, and not far in the future; `putExpiresAt` must still
  be in the future. Otherwise `remote.why` is `stale`. Each `id` runs once.
- `put` must be `https://storage.googleapis.com/homeschool-express-tvphotos/holSnap/{serviceId}/<epoch ms>-<24 hex>.jpg`
  with a query string (V4 signed URL). Other hosts, ports, userinfo and redirects are refused (`url`)
  before the notice is shown.
- Refused while a visit is active (`visiting`) or a child is signed in (`child`: stored visit student,
  `Prefs.activeStudentId`, or explorer `activeStudentId`). Also `busy` if a capture is already running
  or a Play window / parent pause is open. If a visit or child starts before the upload finishes, the
  capture is cancelled, the camera is released, nothing is uploaded, and `why` is `cancelled`.
- The screen wakes, the kiosk comes forward, and a full-screen notice ("The house is taking a picture
  with the front camera") counts down 3, 2, 1. Capture does not start unless that notice is actually
  on screen, and it stays up until the camera is released. About 6 captures per 10 minutes is the
  on-device backstop (`rate`).
- One upright JPEG, longest side ≤ 1600 px, quality ~80, 1 KB–5 MB, no location metadata. HTTP PUT
  with `Content-Type: image/jpeg`; only status 200 is success. The image stays in memory. Errors:
  `no camera`, `busy`, `permission`, `upload`, `notice`.
- Result `{id, ok, why, at, camera, phase}` is written to top-level `remote` and `status.remote`.
  Progress may use `ok: true` with `phase` `notice` or `uploading`. Success is only after the upload:
  `ok: true`, `phase: 'done'`, `why: ''`. A later progress write cannot overwrite the final one.
  Other commands still report `{id, ok, why, at}`.
- The signed URL is never logged and is stripped from the cached policy / `kiosk.on('policy')` /
  `kiosk.policy.get()`.

## Navigation

Navigation is the **system navigation bar**; Little Explorer draws no buttons of its own. As device
owner it is the persistent default home app, and lock task mode enables the Home button
(`LOCK_TASK_FEATURE_HOME`, plus the power menu). Recents and notifications stay off.

| | In the kiosk | In another allowed app |
| --- | --- | --- |
| Back | Closes fullscreen video, then the popup (or goes back inside it), else goes back in page history | That app's own Back |
| Home | Resets to https://us.ed22.org/mobile?headless=true (closes any popup or fullscreen video first) | Returns to the kiosk where the child left off (no reset) |

Returning with Home ends the `status.appUsage` session like any other return to the kiosk.
**Holding** Home (or a long-press assistant gesture) can't be customized by the app. The Home button
needs Android 9+ for the lock task feature; on Android 8 lock task mode hides it.

## Browsing and history reporting

Top-level browsing is limited to the exact host **us.ed22.org**. Links, redirects, `window.open`
popups and `intent:` web fallbacks to any other host are refused; the current page stays on
screen and a short toast says "That page isn't allowed". `tel:`, `mailto:`, Play Store and other
app or browser intents are also refused, so they never open another app. Subresources (images,
scripts, XHR — Stripe, Clarity, CDN images, and so on) still load. Iframe document loads are
not filtered (add-on frames such as `#mToolFrame` and payment iframes would break if they were).
Allowed pages still get a `headless=true` query parameter, without duplicating it or dropping
other query values or the `#hash`. POST form submissions are not rewritten.

**Sign-in popups:** parent sign-in on `/mobile` uses Firebase `signInWithPopup`, which the kiosk
opens in an in-app overlay. Only in that popup, `accounts.google.com`, `accounts.youtube.com`
and `*.firebaseapp.com` may load. Those hosts are not allowed in the main WebView. The offline
page (`file:///android_asset/`), `about:blank`, `data:` and `blob:` are allowed for internal use.
Native allowed-app launching (`kiosk.apps.launch` / `openApp`) is not a WebView navigation and
is unchanged.

> **History reporting is currently off.** `KioskConfig.HISTORY_ENABLED` is `false`, so the app
> sends no history posts and queues no visits, and it deletes any queue left by an older build at
> startup. Set it to `true` and push to turn on the behavior described below.

Every **top-level page visit** (including single-page-app route changes, but not iframes) is
sent as a `POST` to `https://us.ed22.org/me/history`:

```http
POST /me/history HTTP/1.1
Host: us.ed22.org
Content-Type: application/json; charset=utf-8
X-Kiosk-Device-Id: 9774d56d682e549c
Cookie: <the WebView's cookies for us.ed22.org, so you know which user is signed in>

{
  "url": "https://www.example.com/page",
  "host": "www.example.com",
  "title": "Example page",
  "referrer": "https://us.ed22.org/me",
  "visitedAt": "2026-10-30T19:30:12.345Z",
  "deviceId": "9774d56d682e549c",
  "deviceModel": "samsung SM-X200",
  "appVersion": "0.1.0"
}
```

- Any `2xx` response counts as delivered.
- If the device is offline, or the server answers `401`, `403`, `408`, `429` or `5xx`, the
  visit is queued on the device (up to 500) and retried when the network comes back or the
  next visit happens.
- Other `4xx` responses drop the visit so a bad record can't block the queue.
- `title` can be `null` if the page hasn't set one within 1.5 seconds.

## The `kiosk.*` JavaScript API

`window.kiosk` exists only on **https://ed22.org** and **https://\*.ed22.org** pages, and is
there before any of the page's own scripts run. Other sites never see it, and they never get
automatic camera, microphone or location access. Every call returns a Promise.

```js
if (window.kiosk) {
  const battery = await kiosk.getBattery();
  console.log(`Battery ${battery.level}%`, battery.charging ? 'charging' : '');
}
```

### Information

| Call | Returns |
| --- | --- |
| `kiosk.ready` | Promise that resolves once connected; also fires a `kioskready` event on `window`. |
| `kiosk.version`, `kiosk.deviceId` | Filled in once `kiosk.ready` resolves. |
| `kiosk.getBattery()` | `{level: 0-100 int, charging: bool, plugged: 'ac'\|'usb'\|'wireless'\|null}`, plus extras `full, health, temperatureC, voltageMv` |
| `kiosk.getNetwork()` | `{connected: bool, type: 'wifi'\|'cellular'\|'ethernet'\|'none', metered: bool}`, plus extras `online` (internet verified), `downstreamKbps, upstreamKbps`. A VPN reports its underlying type. Any other transport that has internet reports `wifi` |
| `kiosk.getScreen()` | `{on: bool, brightness: 0-1 float or -1 (system default), orientation: 'portrait'\|'landscape'}` |
| `kiosk.isInFocus()` | `true` when the kiosk window has input focus (`false` while, for example, the parent PIN dialog is open) |
| `kiosk.getWifi()` | `{connected, ssid, signal (0-100)}` (`ssid` / `signal` are `null` when not connected), plus extras `enabled, bssid, rssi, signalLevel (0-4), linkSpeedMbps, frequencyMhz, ipAddress` |
| `kiosk.getDevice()` | `{deviceId, serial, manufacturer, brand, model, device, androidVersion, sdkInt, securityPatch, appVersion, isDeviceOwner, lockTaskActive, locale, timeZone, uptimeMs, screen}` |
| `kiosk.getStorage()` | `{totalBytes, freeBytes}` |
| `kiosk.getMemory()` | `{totalBytes, availableBytes, lowMemory}` |
| `kiosk.getLocation({highAccuracy})` | `{latitude, longitude, accuracyM, altitudeM, speedMps, bearing, provider, timestamp}` |

### Events

```js
kiosk.on('battery', b => ...);   // level, charging or plug state changed (same shape as getBattery)
kiosk.on('network', n => ...);   // connectivity changed (same shape as getNetwork)
kiosk.on('focus', e => ...);     // {focused: bool} when the kiosk window gains or loses focus
kiosk.on('screen', e => ...);    // {on: bool} when the screen turns on or off
kiosk.on('nfc', tag => ...);     // a tag was scanned (see NFC)
kiosk.on('speech', e => ...);    // text-to-speech progress (see Speech)
kiosk.on('policy', p => ...);    // the device doc's policy changed (see Device account and policy)
kiosk.on('dns', s => ...);       // the web filter's status changed (same shape as kiosk.dns(), see Web filter)
kiosk.on('play', s => ...);      // the Google Play setup window opened or locked again ({open, deadline, remainingMs})
kiosk.on('midi', m => ...);      // {data: [bytes]} one MIDI message from the open device (see MIDI; sent to the frame that opened it)
kiosk.on('midiClose', () => ...); // the open MIDI device went away
kiosk.on('brightness', b => ...); // after kiosk.setBrightness (same shape as getBrightness)
kiosk.on('volume', v => ...);    // after kiosk.setVolume / setMuted: {level, muted} of the media stream
kiosk.on('quickSettings', a => ...); // the parent changed quickSettings (the allowed object, see Quick settings)
kiosk.off('battery', handler);
```

Events go only to the top-level page (not iframes), and only while it is a trusted ed22.org page.

### NFC

| Call | Returns |
| --- | --- |
| `kiosk.nfc.status()` | `{available, enabled, systemEnabled}`: `available` = the device has NFC, `enabled` = the kiosk is reading tags for the page, `systemEnabled` = NFC is turned on in Android settings |
| `kiosk.nfc.enable()` | Starts reading tags (same shape as `status()`) |
| `kiosk.nfc.disable()` | Stops reading tags (same shape as `status()`) |

While enabled, each scan fires `kiosk.on('nfc', fn)` with:

```js
{
  id: '04A2B3C4D5E6F7',            // tag UID, uppercase hex
  url: 'https://us.ed22.org/x',     // first URI record (incl. inside a smart poster), or null
  records: [                        // NDEF records, [] for tags without NDEF
    { type: 'uri', tnf: 1, url: '…', payload: '…', encoding: 'utf8' },
    { type: 'text', tnf: 1, lang: 'en', payload: 'hello', encoding: 'utf8' },
    { type: 'mime', tnf: 2, mimeType: 'application/json', payload: '{…}', encoding: 'utf8' },
    { type: 'external', tnf: 4, recordType: 'android.com:pkg', payload: '…', encoding: 'utf8' },
    { type: 'smartposter', tnf: 1, url: '…', records: [ … ] },
    // also 'empty', 'well_known' and 'unknown'; binary payloads use encoding: 'base64'
  ],
  techs: ['NfcA', 'MifareUltralight', 'Ndef']
}
```

- Reading uses Android **reader mode**. It works while the kiosk is in the foreground with the screen on and unlocked. While it is on, Android does not open other apps or the browser for scanned tags. Once enabled, it stays on (even on non-ed22 pages, where scans are ignored) until `disable()` is called. After an app restart (including a self-update) it is off until a page calls `enable()` again.
- **Legacy pages:** if the page defines `window.nfcScanResult`, the kiosk turns NFC on after the page loads and calls `nfcScanResult(url)` for each scan, or `nfcScanResult(id)` when the tag has no URL. This matches the old `Android.useJavaScriptCallbackNFC`.
- Devices without NFC: `available` is `false`, and `enable()` does nothing.

### Speech

| Call | Returns |
| --- | --- |
| `kiosk.speak(text)` | Resolves with an utterance id (for example `'u3'`) once queued. Utterances play in order |
| `kiosk.cancelSpeak(id)` | Removes a queued utterance or stops it if it is playing; `false` if it already finished |
| `kiosk.stopSpeaking()` | Stops the current utterance and clears the queue |

`kiosk.on('speech', e => ...)` gets `{id, state}`, where `state` is `'start'`, `'done'`,
`'stopped'` (cancelled or stopped) or `'error'`.

### Native storage

A small key/value store kept by the app. It survives clearing the WebView's cookies and storage,
but not uninstalling the app. It is shared by all trusted ed22.org pages.

| Call | Returns |
| --- | --- |
| `kiosk.storage.get(key)` | The string, or `null` |
| `kiosk.storage.set(key, value)` | `true`. `value` is converted to a string |
| `kiosk.storage.remove(key)` | `true` |
| `kiosk.storage.keys()` | Array of keys, sorted |

Limits: keys are 1-128 characters, values up to 65,536 characters, and at most 500 keys. Calls
over the limit reject with an error.

### Permissions, camera and microphone

Pages on ed22.org can use the **standard web APIs**: `navigator.mediaDevices.getUserMedia()`
for camera and microphone, `navigator.geolocation`, and `devicemotion`/`deviceorientation`
events. As device owner the app grants the Android permissions silently, so kids never see a
prompt. Without device owner, Android shows its normal prompt the first time.

| Call | Returns |
| --- | --- |
| `kiosk.permissions.query()` | `{camera, microphone, location, phone, activity, bluetooth}` as booleans (`bluetooth` = what a Bluetooth MIDI scan needs: Nearby devices on Android 12+, location before) |
| `kiosk.permissions.request(['camera', 'microphone'])` | Same shape, after asking |

### Sensors

```js
const types = await kiosk.sensors.list();           // what this device has
const id = await kiosk.sensors.watch('accelerometer', r => {
  const [x, y, z] = r.values;
}, { rateMs: 100 });
kiosk.sensors.clear(id);
```

Sensor types: `accelerometer`, `gyroscope`, `magnetometer`, `gravity`, `linear_acceleration`,
`rotation_vector`, `game_rotation_vector`, `light`, `proximity`, `pressure`, `humidity`,
`ambient_temperature`, `step_counter`, `step_detector`. Each reading is
`{watchId, type, values, accuracy, timestamp}`. Watches stop when the page navigates away
and pause while the screen is off.

### MIDI

One MIDI device at a time, for keyboards, pianos and other class-compliant MIDI gear. Android WebView has no Web MIDI or
Web Bluetooth, so pages use this instead.

```js
const dev = await kiosk.midi.open({ match: 'piano|keyboard' }); // {name, manufacturer, transport, canSend, canReceive}
kiosk.midi.onmessage = bytes => console.log(bytes);             // one whole message, e.g. [0x90, 60, 100]
kiosk.midi.onclose = () => console.log('unplugged or out of range');
await kiosk.midi.send([0x90, 60, 100]);                          // any bytes, one or more messages, SysEx too
await kiosk.midi.close();
```

| Call | Returns |
| --- | --- |
| `kiosk.midi.open({match?, transport?, timeoutMs?})` | Opens the first device whose name matches `match` (case-insensitive regex, blank = any). USB devices (and Bluetooth MIDI devices Android already has open) are checked first; if none match, it scans for Bluetooth LE MIDI devices for up to `timeoutMs` (default 15000, 1000-60000) and opens the first match. `transport`: `'usb'`, `'bluetooth'` or `'any'` (default). Resolves `{name, manufacturer, transport: 'usb'\|'bluetooth', canSend, canReceive}`. Rejects with `No MIDI device found`, `Bluetooth is off`, `Bluetooth permission denied`, `MIDI is not supported on this device` or `Cancelled` (a newer open or close). Opening closes the previous device |
| `kiosk.midi.send(bytes)` | `true`. `bytes` is an array or Uint8Array of 0-255 (up to 4096). Rejects if nothing is open |
| `kiosk.midi.close()` | `true` if a device was open |
| `kiosk.midi.onmessage = fn` | `fn(bytes)` for each incoming message, split into whole messages (running status expanded, SysEx joined, real-time bytes on their own). Same as `kiosk.on('midi', m => m.data)` |
| `kiosk.midi.onclose = fn` | Called when the open device is unplugged, turned off or goes out of range (not after `close()`) |

- The device closes when the page navigates. Events go to the frame that called `open()`.
- Bluetooth needs the Nearby devices permission (Android 12+) or location (Android 8-11, with location turned on). As
  device owner the app grants it silently; otherwise Android asks the first time. Bluetooth must be on.
- A Bluetooth device can usually be connected to only one app or phone at a time.
- `status.features` includes `'midi'`.

### Device controls

| Call | Effect |
| --- | --- |
| `kiosk.vibrate(ms)` or `kiosk.vibrate([on, off, on, ...])` | Vibrate |
| `kiosk.getBrightness()` | `{supported: true, level: 0-1, min: 0.05, step: 0.05}`: the kiosk window's brightness, or the system setting while the window does not override it |
| `kiosk.setBrightness(level)` | Kiosk screen brightness, clamped to `0.05`-`1.0` and rounded to `0.05`; `-1` returns to the system setting. Resolves `getBrightness()`. Only on /mobile (see [Quick settings](#quick-settings)) |
| `kiosk.getVolume()` / `kiosk.setVolume(0.0-1.0, stream)` | `{music, ring, alarm, notification, system, call}` levels 0-1; `setVolume` with a `stream` sets that stream and resolves the same map |
| `kiosk.setVolume(0.0-1.0)` / `kiosk.setMuted(bool)` | Media volume (no `stream`), or mute it; both resolve `{level, muted}` of the media stream. Only on /mobile |
| `kiosk.getQuickSettings()` | /mobile's quick settings panel in one call (see [Quick settings](#quick-settings)) |
| `kiosk.setKeepScreenOn(true/false)` | Keep the screen awake (on by default) |
| `kiosk.setTorch(true/false)` | Flashlight |
| `kiosk.setOrientation('portrait'/'landscape'/'auto')` | Lock or free screen rotation |
| `kiosk.toast(text)` | Show a short Android message |
| `kiosk.speak(text)` | Text to speech (see [Speech](#speech)) |
| `kiosk.reload()` / `kiosk.goHome()` | Reload, or go back to the start page |
| `kiosk.reboot()` | Restart the device (device owner only) |
| `kiosk.midi.open()` / `send()` / `close()` | A USB or Bluetooth MIDI device (see [MIDI](#midi)) |
| `kiosk.setAuth({token, deviceDocId})` | Signs the app in to Firebase with a custom token and starts listening to the device doc. Resolves `{uid, deviceDocId}`; rejects if `token` is missing or sign-in fails (see [Device account and policy](#device-account-and-policy)) |
| `kiosk.getAuth()` | `{signedIn, uid, deviceDocId, policy}` (`policy` is the cached policy, `{}` if none). When signed in and the device doc has a non-blank `title`, also `deviceTitle` (the manager-set name). |
| `kiosk.signOut()` | Signs out, stops the listener, and clears the device doc id and cached policy |
| `kiosk.setActiveChild(studentId \| {studentId} \| null)` | Sets the child using the tablet (`null` / `""` = parent mode) for the [allowed-apps rules](#allowed-apps-rules): an id string (the students/{id} doc id), or `{studentId}`. An object with no `studentId` field is ignored (no change). Stored on the device, so it works offline. Resolves the active `studentId` (or `null`) |
| `kiosk.apps.list()` | `[{package, label, allowed, until, left, windowUntil, why, icon}]` for launchable installed apps except Little Explorer, for the active child right now. `until` is the entry's own `until` (epoch ms or `null`). `left` = minutes left (`null` = no limit or not allowed), `windowUntil` = epoch ms when the current answer ends (window end, `extraUntil`, `until`; `null` = no end or not allowed), `why` = edRules' reason: `rule`, `extra`, `legacy` (allowed or not, entry without rules), `rules` (no rule applies now: day, child, window or minutes used up), `none` (not in the policy). `icon` is the launcher icon as a 96x96 PNG data URL (`data:image/png;base64,...`), or `null` if it could not be rendered (cached per package + versionCode) |
| `kiosk.policy.set(policy)` (alias `kiosk.setPolicy`) | Pushes a policy from the page, offline too (same shape as the doc's `policy`; `locked` and `command` are ignored). Saved on the device and applied at once if its `rev` is newer than the doc's (see [Policy from the page](#policy-from-the-page)). Resolves `{rev, source}`; rejects when not signed in |
| `kiosk.policy.get()` | `{policy, rev, source: 'doc' \| 'local'}`: the policy in force (`rev` 0 = none) |
| `kiosk.policy.need({studentId, date, unmet})` | "Must finish first": `date` is `yyyy-MM-dd`; `unmet` (at most 50 keys of at most 220 characters) are the `plan:<planId>` / `tool:<toolId>` (apps: `tool:app:<package>`) prerequisites not done yet. While the active child is `studentId` and `date` is today here, an `allowedApps` rule whose `requires` array has an unmet key is skipped (`why: 'requires'` when only those rules would allow; "Allow for a while" still wins; never the legacy `until`). Parent mode is never gated; another child's or an old need changes nothing. Saved on this tablet only (replaced each time, works offline), then re-evaluated at once. Resolves `{ok: true}`, or `null` when refused (more than 50 keys, a key over 220 characters, or a bad shape; the last good need is kept); listed as `'requires'` in `status.features` |
| `kiosk.apps.usageByChild()` | Same map as `status.appUsageByChild`, from the local session log |
| `kiosk.apps.launch(package)` | Opens the app; rejects unless the policy allows it right now |
| `kiosk.install(url, {sha256?, package?, versionCode?, certSha256?})` / `kiosk.apps.install({url, ...})` | Starts a silent install from an https APK (Ed22 approves before calling); resolves `{id, at, phase, ok, why, package, versionCode, source}`. See [Installing other apps](#installing-other-apps) |
| `kiosk.installStatus()` / `kiosk.apps.installStatus()` | The last install's payload (`phase: ''` if none) |
| `kiosk.apps.usage()` | Time spent in apps opened through Little Explorer: `{"yyyy-MM-dd": {"<package>": {seconds, label, opens}}}` for the last 14 days (same as `status.appUsage`, see [Device account and policy](#device-account-and-policy)) |
| `kiosk.play.open({minutes}?)` | Opens a temporary Google Play setup window and launches Play (default 15 minutes, clamped to 1–60). Resolves `{open, deadline, remainingMs}`. Rejects if Play is not installed or could not be started. The native side does not prompt for the parent PIN (see [Setting up Google Play](#setting-up-google-play)) |
| `kiosk.play.close()` | Ends the window, restores the lockdown, and brings Little Explorer to the front if needed. Resolves the closed status |
| `kiosk.play.status()` | `{open, deadline, remainingMs}` (`deadline` / `remainingMs` are `null` when closed) |

| `kiosk.call(method, args)` | Low-level access to any of the above by name |

### Quick settings

/mobile's quick settings panel uses the same contract as the laptops' `window.linux` (ed22
`laptop-quick-settings/BRIDGE-SPEC.md`). The parent sets `quickSettings` at the top level of the device doc
(`{brightness: true, volume: true, wifi: false, switchAccounts: false, studentIds: []}`; missing keys are these
defaults). The app keeps the last value it saw (works offline) and fires `kiosk.on('quickSettings', allowed)` when it
changes. `status.features` lists `quickSettings`.

`kiosk.getQuickSettings()` never rejects and resolves
`{allowed: {brightness, volume, wifi: false, switchAccounts, studentIds}, brightness, volume, wifi, network: {online, type}, activeStudentId}`
(`brightness` as `getBrightness()`, `volume` as `{level, muted}`, `wifi` as `getWifi()`, `type` as `getNetwork()`). The tablet
cannot scan or join Wi-Fi, so `allowed.wifi` is always `false` and `kiosk.wifi.list()` / `kiosk.wifi.connect()` reject `unsupported`.

The setters (`setBrightness`, `setVolume` with or without a stream, `setMuted`) run only from the top frame of an
ed22.org page whose path is `/mobile` (the WebView's current URL, so a pushState away counts); elsewhere they reject
`not mobile`. Then they reject `not allowed` when the parent turned that control off. `switchAccounts` / `studentIds`
are for /mobile, which switches with `kiosk.setActiveChild` and asks for the PINs. Ring my device is native and not affected.

[`docs/kiosk-test.html`](docs/kiosk-test.html) exercises every call. Host it anywhere on
ed22.org and open it in the kiosk.

## Device account and policy

Once a parent signs in on https://us.ed22.org/mobile, the page creates the device's Firestore doc
(Firebase project `homeschool-express`) and hands the app a Firebase **custom token**:

```js
const {uid, deviceDocId} = await kiosk.setAuth({token, deviceDocId});
```

The app signs in natively (the session survives restarts), saves `deviceDocId`, and from then on
works with `share/library/myItems/<deviceDocId>` (type `explorerDevices`, created by /mobile, never
by the app) from the Application, so it keeps working while /mobile isn't loaded.

**Written by the app:** only fields inside `status`, with `update()` and dotted paths (never `set()`),
when signing in, at app start and every 15 minutes (WorkManager, when online):

```js
status: {
  lastSeen: serverTimestamp, version: '0.1.142', versionCode: 142,
  model, manufacturer, androidVersion,
  battery: 0.87,            // 0-1
  charging: true,
  deviceId,                 // same as kiosk.deviceId
  deviceOwner: true,
  policyNote: '',           // e.g. 'Allowed apps not enforced: app is not device owner'
  timeZone: 'America/Phoenix',          // the tablet's IANA time zone (rules use its local time)
  features: ['rules', 'ruleLimits', 'strict', 'localPolicy', 'elsewhere', 'appsUsageByChild', 'appsEvent', 'openApp',
             'brightness', 'volume', 'openUrl'],
  brightness: 0.55,         // 0-1, kiosk window / system
  volume: 0.4,              // 0-1, media stream
  muted: false,
  policyRev: 1793768520000,             // rev of the policy in force (0 = none)
  policySource: 'doc',                  // 'doc' | 'local' (pushed with kiosk.policy.set)
  installedApps: [{package, label}]   // launchable apps, excluding Little Explorer
  appUsage: {                         // last 14 days, keyed by local date (device timezone)
    '2026-11-02': {'com.example.app': {seconds: 754, label: 'Example', opens: 3}}
  }
  appUsageByChild: {                  // last 7 days, by local date, then studentId ('parent' = no child)
    '2026-11-02': {'ava': {'com.example.app': {seconds: 600, opens: 2}}}
  }
}
```

`status.appUsage` is a rough log that needs no Usage access permission: it only counts apps
opened through Little Explorer (`kiosk.apps.launch`), from the launch until the kiosk is back in
front (including expiry, `goHome` and the system Home button), the screen turns off, or another app is launched. Time spent
in an app it switches to by itself is counted for the launched app. Sessions under 2 seconds are
ignored, one session counts at most 12 hours, and a session's time (and its `opens`) goes to the
date it started. The open session is kept in prefs, so it survives the app's process being
killed. The whole map is written as one value, only when it changed since the last successful
write, and a status report is sent after each session ends. A page on the tablet gets the same map from
`kiosk.apps.usage()`.

`status.appUsageByChild` comes from the per-child session log the rules use: every session is kept for 14 days as
`{pkg, studentId, startMs, endMs}`, split at local midnight and when the active child changes (both pieces count
for their own day / child; only a new launch counts as an `opens`). If the screen turns off and back on while the
app is still in front, the time after it counts here and for the limits, but not in `status.appUsage` (unchanged).
It is written only when it changed, like `appUsage`.

No icons are stored here; a page on the tablet gets them from `kiosk.apps.list()`. To keep writes small, `status.installedApps` is rewritten only when installed apps change
(packages, versionCodes or labels, compared with a hash of the last successful write); the other
`status` fields are updated every time without touching it.

**Read by the app:** the `policy` field, through a snapshot listener. The last policy is cached on
the device, so it still applies offline and after a reboot. Listener errors (such as
`PERMISSION_DENIED`) are logged (`adb logcat -s DeviceSync`), shown in Parent menu › Account, and
retried every 5 minutes.

```js
policy: {
  allowedApps: [{package: 'com.example.app', until: number (epoch ms) | Timestamp | null,  // null = no end time
                days?, studentIds?,                                  // legacy: only used without rules
                rules?: [{days?: [0-6], studentIds?: [id], start?: 'HH:MM', end?: 'HH:MM', minutesPerDay?: n}],
                extraUntil?: ms,
                elsewhere?: {<studentId>: {date: 'yyyy-MM-dd', minutes: n}}}],  // minutes used today on other tablets
  strict?: true,        // lock everything unless a rule allows it (see Allowed-apps rules)
  rev?: number,         // epoch ms; the newer of doc / kiosk.policy.set wins
  locked: false,
  command: {id: 'c-123', type: 'reload' | 'goHome' | 'reboot'}
        // or {id: '<epoch ms>', type: 'openApp', package: 'com.android.vending'}
        // or {id: '<epoch ms>', type: 'openTool', studentId, toolId, title}   (opened by /mobile)
        // or {id: '<epoch ms>', type: 'playWindow', minutes?: 15}             // 0 = close; or type: 'playWindowClose'
        // or {id: '<epoch ms>', type: 'installApp', url, sha256?, package?, versionCode?, certSha256?}  // also runs while locked
        // or {id, type: 'setBrightness', level}          // level 0.05-1
        // or {id, type: 'setVolume', level?, muted?}     // either or both
        // or {id: '<epoch ms>', type: 'openUrl', url}    // http(s); same freshness / locked rules as openApp
}
```

- **`allowedApps`**: as device owner, the lock task allowlist becomes Little Explorer + the file
  picker, Share sheet, permission prompts, camera / photo picker + every app allowed right now for the
  active child (see [Allowed-apps rules](#allowed-apps-rules)), so those apps can be opened (see
  `kiosk.apps.launch`) without leaving kiosk mode. If an app stops being allowed while the kiosk isn't
  in front, the kiosk is brought back to the front. Launchable and Share-sheet apps that are not allowed
  for the active child are **hidden** (`setApplicationHidden`) so they cannot appear on a Share sheet or
  be opened from another app; if hiding a package is refused it is **suspended** instead. Hidden apps
  stay listed in `status.installedApps` so a parent can still allow them. They are shown again when the
  app becomes allowed, when the active child changes to one who may use it, when a parent pauses the
  kiosk, and when device owner is removed. Essential system packages (keyboards, WebView, System UI,
  camera, pickers, the chooser, dialer / telephony, Play services, Settings) are never hidden. On
  Android 11+ lock task also sets `LOCK_TASK_FEATURE_BLOCK_ACTIVITY_START_IN_TASK`, so an allowed app
  cannot start a non-allowlisted activity inside its own task (the Share-sheet escape). Apps are never
  uninstalled. Without device owner, nothing is enforced and `status.policyNote` says so.
- **`activeStudentId`** (top level of the doc, written by /mobile): see [the active child](#allowed-apps-rules).
- **`locked: true`**: the native `#1F2A44` lock cover is not drawn. The WebView is kept on
  `/mobile` (and sent there if it had navigated away) so `/mobile` can show its pure-black
  Locked parent-PIN screen, the same as Linux. Native lock enforcement stays: allowed apps are
  taken away, the kiosk is brought back if another app is in front, and timed open commands
  (`openApp`, `openTool`, `openUrl`, …) are dropped. Policy reaches `/mobile` from the cached
  device doc (`locked` always comes from the doc), `kiosk.policy.get()` / `kiosk.getAuth().policy`
  after load, and `kiosk.on('policy')` on change. `/mobile` can turn the screen off after idle
  with `kiosk.screenOff`. Corner taps still open the Parent Menu PIN. Unlocked, the screen stays
  as before (including staying on while plugged in).
- **`command`**: runs once per `id` (the last handled id is remembered on the device, including
  across sign-outs). `reboot` needs device owner. Note: a command that is already in the doc when
  a device first signs in runs once. The policy in the same snapshot is applied first, then the command.
  **`openApp`** (`status.features` has `'openApp'`) opens `package` like `kiosk.apps.launch` (usage session,
  alarm, back to the kiosk when its time ends or its entry is removed). It is dropped (id still used up) when
  the id isn't epoch ms or is more than 2 minutes old, when `locked` is true, or when the app isn't allowed
  right now in the policy in force.
  **`openTool`** (`status.features` has `'openToolFront'`) is opened by the /mobile page itself (it gets the policy
  through `kiosk.on('policy')` and runs each id once). Natively, the kiosk is only brought to the front, above any
  Android app the child has open, with the same 2-minute and `locked` checks as `openApp`. Nothing else is done natively.
  **`playWindow`** (`status.features` has `'playWindow'`) opens the Google Play setup window for `minutes` (default 15,
  max 60) and launches Play, like `kiosk.play.open`. `{minutes: 0}` or **`playWindowClose`** closes it like
  `kiosk.play.close`. Same 2-minute and `locked` checks as `openApp`. The result is written to `status.remote`
  `{id, ok, why, at}`. See [Setting up Google Play](#setting-up-google-play).
  **`installApp`** (`status.features` has `'installApp'`) installs an app from an https APK like `kiosk.install()`. Progress in `status.appInstall`, the result in `status.remote`. See
  [Installing other apps](#installing-other-apps).
  **`setBrightness`** (`status.features` has `'brightness'`) sets the kiosk window brightness from `level` (clamped to 0.05–1).
  **`setVolume`** (`status.features` has `'volume'`) sets media `level` (0–1) and/or `muted`. Both run while locked.
  **`openUrl`** (`status.features` has `'openUrl'`) loads an `http://` or `https://` URL in the kiosk WebView (headless, same host rules as other top-level pages). Same 2-minute and `locked` checks as `openApp`.
  Each of these writes `status.remote` `{id, ok, why, at}` and, for brightness/volume, refreshed `status.brightness` / `status.volume` / `status.muted`.
- In the page, `kiosk.on('policy', fn)` gets the new policy on each change (`until` as epoch ms),
  and `kiosk.getAuth()` includes the cached one.

### Device event log and recovery

The app keeps a small log of events on the device (the newest 200, in `files/kiosk-log.json`) and uploads it with
the status fields (`status.features` has `'deviceLog'`):

- **`status.log`**: the newest 50 entries, oldest first: `{at, kind, msg, detail?, n?, lastAt?}`. `at` is epoch ms.
  A repeat of the newest entry is folded into it (`n` = count, `lastAt` = newest time), so an offline retry loop
  doesn't push everything else out. `kind` is one of `appStart`, `pastExit` (Android 11+: how the previous run
  ended, from the system's own record: crash, ANR, low memory, killed, updated…), `crash` (with the stack in
  `detail`), `relaunch`, `rendererGone`, `kioskStopped` / `kioskBack` (left the screen with lock task off and no allowed
  app open), `kioskDestroyed`, `leftKiosk` (the watchdog reopened the kiosk), `loadFailed` (code, description, URL),
  `httpError` (5xx on the main page), `network` (internet lost / back, with how long), `pageRecover`, `lowMemory`,
  `openTool`.
- **`status.lastExit`**: `{at, why}`, the last time the kiosk left the screen unexpectedly.

Both are written only when they changed, in the same `update()` as the other status fields, and also when the
internet comes back (the device-doc listener is restarted then too, if it had failed).

Recovery:

- **Offline page**: a failed main-page load shows `offline.html`, which retries every 10 seconds. When Android reports
  validated internet again, the app leaves it at once. A page that started loading while offline and had failed
  requests is reloaded once the internet is back; a page that loaded fine is never reloaded for a Wi-Fi blip.
- **Renderer gone**: every WebView (popups too) handles it, so the app is not killed; the activity is rebuilt on the
  start page (after 3 deaths in 2 minutes, it waits 15 seconds first).
- **Crash**: the stack is logged, and while the kiosk should own the screen (device owner, PIN set, not paused from the
  parent menu) it reopens itself after 2 seconds (60 seconds after 3 crashes in 2 minutes), without the system crash box.
- **Watchdog**: about once a minute while the app runs, and on screen on: if the kiosk should own the screen and no
  allowed app is open, it reopens Little Explorer when its activity is gone, or when it was not in front with lock
  task off on two checks in a row. Pickers and prompts (lock task still on) are left alone.

### Allowed-apps rules

The rule logic is a Kotlin port (`Rules.kt`) of ed22's `edRules.js`, tested on the same shared cases
(`app/src/test/resources/cases.json`, `./gradlew testDebugUnitTest`).

- **Entries without `rules`** work exactly as before: allowed while `until` is null or in the future (plus the
  optional top-level `days` / `studentIds`).
- **Entries with `rules`**: allowed if `extraUntil` is in the future (every child, past rules and limits; the time
  still counts as used), or if **any** rule matches the day, the active child and the time window and still has
  minutes left. The top-level `days` / `studentIds` are then only a copy for older /mobile builds and are ignored.
  Times are the tablet's local time; `start` is inclusive, `end` exclusive; `start` > `end` is overnight, and its
  `days` are the day it starts; no `start`/`end` = the whole day. `days` are 0 = Sunday … 6 = Saturday.
- **Limits** (`minutesPerDay`) count per child, per rule, per window (for an all-day rule, per local day), from
  the session log above, including the app that is open now. In parent mode (no active child) `studentIds` are
  ignored and a limit counts everyone's use. If several rules match, the one with the most minutes left wins.
- **`policy.strict: true`** locks everything unless a rule allows it: (a) in parent mode (no active child),
  entries with `rules` allow nothing except a future `extraUntil`; (b) entries without `rules` allow only while
  `until` is a number in the future (`until: null`, `days`, `studentIds` grant nothing); (c) an entry with an empty
  `rules` list allows nothing. Without `strict` nothing changes.
- **`elsewhere`**: `elsewhere[studentId] = {date, minutes}` is that child's use of the app on other tablets today.
  When `date` is today in the tablet's time zone, `minutes` is added to the child's used minutes in every limited
  rule of that app (even outside a rule's window, so it errs on the strict side). Ignored on other dates and in parent
  mode.
- **The active child** is the device's `studentId` (null = parent mode). `kiosk.setActiveChild(id | {studentId} | null)` sets it right
  away, offline too (`null` / `""` = parent mode; an object with no `studentId` is ignored). The doc's top-level `activeStudentId` also sets it, but only when that value changes in the
  doc (no other id field name is read), so a stale doc value doesn't undo a newer local `setActiveChild()`. A change splits the open session and
  re-checks the rules.
- **`kiosk.on('apps', fn)`** gets `{allowed: [package, …]}` whenever the allowed set changes (a window opens or
  ends, minutes run out, extra time ends, a policy or child change). The check alarm also fires at the next start of
  any timed rule, so an opening window is noticed on time.
- **Sending the child back:** while an app opened from the kiosk is in front, one exact alarm is set for the
  earliest of: its window end, its minutes running out, `extraUntil`, `until`, the soonest end of any other allowed
  app, and the next local midnight. When it fires the rules are re-checked: the lock task allowlist is updated and,
  if the open app is no longer allowed, the kiosk comes back to the front. About a minute before the open app runs
  out a "1 minute left" toast is shown. The alarm is re-armed on launch, child change, policy change, time or
  time-zone change, app start and boot. Lock task packages are also refreshed right before each launch, so an app
  whose window just opened can start.
- **Exact alarms:** the app declares `USE_EXACT_ALARM` (Android 13+) and `SCHEDULE_EXACT_ALARM` (Android 12).
  If exact alarms are still not allowed, an inexact alarm is used and the child may be sent back a few minutes late.
- **Automatic date and time:** as device owner the app turns on automatic date, time and time zone
  (`setAutoTimeEnabled` / `setAutoTimeZoneEnabled` on Android 11+, `setAutoTimeRequired` on Android 8–10, which
  only forces automatic time), so a child can't dodge the rules by changing the clock.

### Policy from the page

`kiosk.policy.set(policy)` saves the page's policy on the device (kept across restarts, cleared on sign-out) and
applies it at once: rules, lock task allowlist and the check alarm. The doc's policy and the local one are both kept;
the one with the higher `rev` (epoch ms, missing = 0) is in force, and a tie goes to the doc. So a doc snapshot with
an older or missing `rev` doesn't replace a newer local push, and a newer doc policy does. `locked`, `command`, `hol` and
`dns` always come from the doc. `kiosk.on('policy')`, `kiosk.getAuth().policy` and `kiosk.policy.get()` show the policy in
force; `status.policyRev` / `status.policySource` report it (a status report is sent when either changes).

**Firestore rules** must let the signed-in custom-token uid read the doc and update its `status`
field (for example, that uid is in the doc's `_writeIds` / `_readIds`).

### Web filter

`policy.dns` (written only by the Ed22 cloud, `/project/mobile/cloud/dnsFilter`) turns on a NextDNS filter through
Android's Private DNS (Android 10+, device owner). The family tablet reads it from its `exp_` doc, a House of Learning
tablet from its house explorer doc; `kiosk.policy.set` never carries it.

- **Pick** (`DnsPlan.pick`, the same rules as the web side's `pick`): the first `windows` entry for today / now / the
  active child, else `byStudent[studentId]`, else `host`. House tablets never use `byStudent`. Re-picked on a `rev`
  change, a child change, each window start or end (exact alarm), boot, network change, screen on, and the 15-minute report.
- **Apply:** `setGlobalPrivateDnsModeSpecifiedHost` on a worker thread, then `DISALLOW_CONFIG_PRIVATE_DNS`. Hosts must
  end in `.dns.nextdns.io`, otherwise they are ignored and `err: 'BAD_HOST'` is reported. The mode in force before the
  first apply is saved and restored (and the restriction lifted) when `policy.dns` is removed or `on: false`.
- **Can't connect:** after 60 s of the filter failing on the default network (at once on a captive portal, or when the
  set call fails for 60 s), the tablet switches to opportunistic Private DNS so it stays online and reports
  `mode: 'fallback'`. It tries the filter again every 5 minutes and on every network change, and switches back by itself.
  A fallback lasting 5 minutes sends one `{action: 'alert'}` POST (with the tablet's own Firebase ID token) per episode;
  the cloud emails the parent / house. No network at all (airplane mode) is not a failure.
- **Bypasses:** Chrome gets the managed config `DnsOverHttpsMode: off`; in child mode Firefox, Brave, Opera, Samsung
  Internet and DuckDuckGo are never allowed (not even extra time) and `DISALLOW_CONFIG_VPN` is set.
- **Report:** `status.dns` (family) or top-level `dns` (house) = `{mode: 'host'|'fallback'|'off'|'unsupported', host, why,
  rev, ok, err, since, at}`, written right after an apply / fallback / restore and with every status report; `'dns'` is
  in `status.features` (house: top-level `features`). `kiosk.dns()` returns the same plus `paused` / `text` for the
  parent-mode banner.
- The filter state is kept in its own prefs: Sign out and the end of a House of Learning visit don't clear it, and an
  offline boot re-applies the last `policy.dns`.

## Automatic updates

**To ship an update, push to `main`.** GitHub Actions builds a signed APK and publishes it with
an update manifest. Each kiosk checks that manifest at app start and every 6 hours (when it has
a network), and installs anything newer.

- **Version numbers:** CI sets `versionCode` to the workflow run number + 100 and `versionName`
  to `0.1.<versionCode>`. Every push to main is therefore newer than the last. Local builds
  are `versionCode` 1 unless you set `KIOSK_VERSION_CODE` / `KIOSK_VERSION_NAME`.
- **Manifest** (`update.json`): `{"versionCode": 142, "versionName": "0.1.142", "url":
  "ed22-kiosk-142.apk", "sha256": "…"}`. `url` can be relative to the manifest or absolute,
  and must be https.
- **On the device:** if `versionCode` is higher than the installed one, the kiosk downloads the
  APK, checks its SHA-256, and installs it with PackageInstaller. As **device owner** this is
  silent. Android then restarts the kiosk, which locks itself again. Without device owner, the
  kiosk only reports in the parent menu that an update is available. Android rejects any APK that
  is not signed with the same key.
- **Every build** becomes a GitHub Release tagged `build-<versionCode>` (APK + `update.json`),
  and is also kept as the run's `ed22-kiosk-apk` artifact. To stop a bad build from spreading,
  delete its release (or mark it pre-release) so that the previous one becomes "latest", and then
  push a fix. Android never installs a lower `versionCode`, so kiosks that already updated have
  to wait for that fix.

### Where updates are published

Updates are published as **GitHub Releases** of this (public) repository. Kiosks poll
`KioskConfig.UPDATE_MANIFEST_URL`, which is
`https://github.com/apex2060/ed22-kiosk/releases/latest/download/update.json`, the manifest of
the newest release. Its `url` points at that release's APK
(`…/releases/download/build-<n>/ed22-kiosk-<n>.apk`). No token is needed.

To host updates somewhere else (for example `https://us.ed22.org/kiosk/update.json`), copy each
release's `update.json` and APK there, change `UPDATE_MANIFEST_URL`, push, and install that build
on each kiosk once.

The first build that contains the updater must also be installed by hand (`adb install -r`).

## Building

GitHub Actions builds the APK on every push and pull request (see `.github/workflows/build.yml`);
download it from the run's **Artifacts**. Only pushes to `main` are published as updates.

Every build must be signed with the **same key**, or `adb install -r` updates will fail. Add
these repository secrets (Settings › Secrets and variables › Actions):

| Secret | Value |
| --- | --- |
| `KIOSK_KEYSTORE_BASE64` | `base64 -w0 release.jks` |
| `KIOSK_KEYSTORE_PASSWORD` | keystore password |
| `KIOSK_KEY_ALIAS` | key alias |
| `KIOSK_KEY_PASSWORD` | key password |
| `GOOGLE_SERVICES_JSON_BASE64` | `base64 -w0 google-services.json` (Firebase config for `org.ed22.kiosk` in project `homeschool-express`) |

To build locally with Android Studio or the Android SDK, put the same values in a
`keystore.properties` file at the repository root (it is git-ignored):

```properties
storeFile=release.jks
storePassword=...
keyAlias=...
keyPassword=...
```

and copy the Firebase config to `app/google-services.json` (also git-ignored; the build fails
without it), then run `./gradlew assembleRelease`. Without a signing key the release build falls back to the
debug key.

## Configuration

Everything site-specific is in
[`KioskConfig.kt`](app/src/main/java/org/ed22/kiosk/KioskConfig.kt): the start page, the history
endpoint, the trusted domain for `window.kiosk`, the corner-tap settings, and the update manifest URL.
