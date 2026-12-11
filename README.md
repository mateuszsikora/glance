# Glance

[![Android CI](https://github.com/mateuszsikora/glance/actions/workflows/android.yml/badge.svg?branch=main)](https://github.com/mateuszsikora/glance/actions/workflows/android.yml)

Give an old Android tablet a second life as a dedicated Home Assistant or web dashboard.

Glance is a lightweight, self-hosted Android kiosk for an always-on, wall-mounted display. It supports multiple dashboard views, browser-based configuration from another device, Device Owner kiosk mode, automatic brightness, scheduled screen control, a watchdog, and Home Assistant MQTT discovery.

The project targets Android 14 (API 34) and supports Android 8.0 (API 26) and newer. Development and security fixes track the latest `main` branch and the most recent release.

> [!WARNING]
> Device Owner provisioning can require a factory reset. Android only accepts an update to an installed Device Owner when the APK is signed with the same certificate. Back up your signing key before provisioning and read the signing section below.

## Features

- fullscreen, swipeable WebView dashboards with origin-restricted top-level navigation;
- day- and time-based dashboard profiles and a touch-to-return idle URL;
- Device Owner LockTask mode and boot recovery;
- ambient-light and MQTT-controlled brightness;
- scheduled screen on/off, including overnight windows;
- Home Assistant MQTT discovery with retained state and availability, including battery level and charging state for smart-plug charge control;
- watchdog health checks, memory-pressure recovery, and an automatic reload once a dashboard comes back after a server restart or network outage;
- PIN-protected remote configuration from any browser on the same LAN;
- optional self-hosted over-the-air updates, signed with your own key;
- encrypted MQTT password storage with no cloud account or companion app required.

See [the architecture overview](docs/architecture.md) for component and data-flow details.

## Who is this for?

Glance is intended for people who want to reuse an older Android tablet as a dedicated smart-home or information display. It is a good fit when you:

- already have a Home Assistant, Grafana, or other web dashboard;
- want the tablet to start automatically and remain in a controlled kiosk UI;
- are comfortable using ADB once for installation and Device Owner provisioning;
- prefer a local application with no analytics, advertising, or project-operated cloud service.

Glance is distributed as source code and as *unsigned* release artifacts, so you must sign the application yourself. Releases will never contain a signed APK: an installed Device Owner can only be updated by an APK carrying the certificate it was provisioned with, so a signed release would bind every installation to the maintainer's key for good. Building from source and signing the published artifact are equally supported paths. See [Self-hosted updates](#self-hosted-updates).

## Configure the tablet from your computer

Once the tablet is mounted, you do not need to take it down or type long URLs on its touchscreen.
Glance can expose an opt-in settings panel directly on your local network:

```text
http://192.168.1.42:8080/
```

Open that address from a computer or phone, sign in with the tablet's settings PIN, and manage:

- dashboard URLs, allowed login origins, rotation and scheduled content profiles;
- the idle-screen URL and inactivity timeout;
- automatic and minimum/maximum brightness;
- screen wake and turn-off schedules, the memory trend, and scheduled restarts and tablet reboots;
- Home Assistant MQTT connection and discovery;
- remote access and the settings PIN itself.

The read-only **Debug Info** section shows the same diagnostic summary as on-device settings,
including tablet model, Android version/security patch, CPU architecture, display resolution and
refresh rate, RAM, available data storage, battery level/temperature, power saving, WebView version,
app Java heap usage/limit, device uptime, and configuration status.
Reload the page for a fresh sample without interrupting the tablet display. The summary can be
copied into an issue and omits private addresses and credentials.

The **Diagnostic log** section controls an opt-in journal kept on the tablet. It is off by default
and also has a switch under Debug Info in on-device settings. While on, it records every reload with
its cause, idle-screen changes, page load failures, renderer crashes, charger and display events,
memory trim signals, and a memory sample every 5 minutes: available memory, swap use, the kernel's
unreclaimable memory (`slabUnreclaim`), and the app's footprint. Every entry also carries the app's
allocated native heap, so the cost of each event shows as the step between entries. It works without
adb, including on vendor builds that hide application logcat output. The panel shows the latest
entries and can download or clear the full log. Entries contain no addresses or credentials. Turn it
off once the problem is understood, so the tablet does not keep writing to storage. Turning it off
keeps the recorded entries readable until **Clear log**.
Whether the app's memory keeps growing is shown in the **Memory** section; see
[Memory and scheduled restarts](#memory-and-scheduled-restarts).

Changes are validated and applied immediately without restarting the application. The browser talks
directly to the tablet—there is no Glance cloud service, account, or separate desktop application.
Remote configuration is disabled by default and the tablet shows the correct URL when it is enabled.
See [Networking](#networking) for the HTTP security model.

## Quick start

1. Prepare a dedicated tablet running Android 8.0 or newer. Device Owner provisioning normally requires a factory reset and no configured accounts.
2. Configure a stable release signing key using the instructions below.
3. Build and install the release APK.
4. Provision Glance as Device Owner with `adb shell dpm set-device-owner com.glance/.AdminReceiver`.
5. Launch Glance, tap the top-right corner five times, create a settings PIN, and configure the dashboard and optional MQTT integration.

To continue configuration from a computer, enable `Remote configuration`, save, and open one of
the displayed addresses from a device on the same network. Sessions expire after 30 minutes,
repeated wrong PINs trigger the same lockout as on-device settings, and a PIN change signs out all
remote sessions.

Use a disposable test device before provisioning a tablet you depend on. Changing the application ID or signing key later can require another factory reset.

## Building

Requirements: JDK 17, Android SDK platform 37, and Build Tools 36.0.0. The checked-in Gradle Wrapper supplies Gradle 9.5.

Point Gradle at your SDK by creating an untracked `local.properties`:

```properties
sdk.dir=/Users/<you>/Library/Android/sdk
```

### Debug

```sh
./gradlew assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

### Release

Release builds are signed from an untracked `keystore.properties` in the project root. Create the keystore once and keep it safe. An APK signed with a different key cannot update the installed app; replacing a Device Owner app may require a factory reset.

```sh
keytool -genkeypair -v -keystore glance-release.jks -alias glance \
  -keyalg RSA -keysize 2048 -validity 10000 \
  -dname "CN=Glance Kiosk, OU=Home, O=Glance, C=PL"
cp keystore.properties.example keystore.properties   # then enter your passwords
./gradlew assembleRelease
adb install -r app/build/outputs/apk/release/app-release.apk
```

Without `keystore.properties`, Gradle produces an unsigned release. This prevents a public artifact from silently inheriting a developer's debug identity.

To update a tablet originally provisioned with a debug APK, opt in explicitly and use the exact same backed-up debug keystore:

```sh
./gradlew -PuseDebugSigning=true assembleRelease
```

Never commit a keystore, `keystore.properties`, passwords, or a private signing certificate.

## Provisioning as Device Owner

LockTask kiosk mode and hardware screen-off require Glance to be Device Owner. The device must have no configured accounts; on a used tablet this normally means a factory reset.

```sh
adb shell dpm set-device-owner com.glance/.AdminReceiver
```

`Exit Kiosk Mode` in the protected settings screen suspends automatic relaunch, cancels screen alarms, clears temporary kiosk policies, and stops the foreground services. It also closes the dashboard, so any way back into Glance resumes kiosk mode: launch Glance again, or select it as the Home app.

### Forks and application identity

The published application ID is `com.glance`. Fork maintainers should choose a unique `applicationId` and namespace before provisioning devices or publishing an APK. Changing identity later creates a different Android app and cannot update an existing `com.glance` Device Owner installation. Likewise, changing the signing certificate can require removing Device Owner state or factory-resetting the tablet.

## Scheduled content and idle screen

`Dashboard URLs` remain the default content. Enable `Show different dashboards on a schedule` to replace them with local-time profiles. Each profile is a row with a start time, the days it applies to, and one or more URLs — add rows with `+ Add profile` on the tablet or in the remote panel.

A profile starts at its configured minute on each selected day and remains active until the next profile starts, including across midnight. Leaving every day unselected means the profile repeats daily. When a day-specific profile and a daily profile start at the same minute, the day-specific one wins. Several URLs in one profile become swipeable and use the existing auto-rotation setting.

For example, a weekday profile at 06:00 stays on screen through Friday night until a weekend profile takes over on Saturday at 09:00.

A save posted programmatically to the panel may send an equivalent text form instead of rows, one mapping per line, in a `contentProfiles` field:

```text
Mon-Fri 06:00 | https://dashboard.example.test/work
Sat,Sun 09:00 | https://dashboard.example.test/weekend
18:00 | https://dashboard.example.test/evening
18:00 | https://weather.example.test/
```

Day prefixes accept single days (`Mon`), ranges (`Mon-Fri`, including wrapping ones such as `Fri-Mon`), comma-separated lists (`Mon,Wed,Fri`) and the aliases `weekdays`, `weekend` and `daily`. Omitting the prefix means every day.

The optional idle screen loads a separate URL after the configured number of minutes without a touch. Its first touch is consumed and returns to the profile for the current time, so it cannot accidentally activate dashboard controls. The idle timer is suspended while the display is logically or physically off. The idle URL keeps the display powered; use the separate screen ON/OFF schedule when the goal is to save power.

## Networking

Home Assistant is commonly hosted over plain `http://` on a local network, so Glance currently allows cleartext application traffic. MQTT commonly uses plain TCP port `1883`. Both expose traffic to other participants on that network. Prefer a valid HTTPS dashboard and an `ssl://` MQTT broker whenever possible, and use Glance only on a network you trust.

The optional remote configuration panel listens on TCP port `8080` on the tablet's network
interfaces. It is disabled by default and requires the settings PIN. The embedded server accepts
only a small bounded subset of HTTP needed by its forms, limits concurrent requests and request
sizes, uses short-lived `HttpOnly`/`SameSite` sessions and CSRF tokens, and never sends the stored
MQTT password to the browser. A blank MQTT password field preserves the stored credential; use the
explicit checkbox to clear it.

The panel deliberately uses HTTP so a browser can connect directly by IP without certificate
setup. Consequently, the PIN and any newly submitted MQTT password are not encrypted in transit.
Enable it only on a trusted LAN, keep untrusted clients off that network, and disable the panel
after use when persistent access is unnecessary. Reserving the tablet's address in DHCP keeps its
URL stable. Android 17 requires an additional local-network runtime permission after the app moves
to target SDK 37; the current target SDK 34 continues to use the existing `INTERNET` permission.

Top-level WebView navigation stays on the configured dashboard origin by default. If a dashboard uses OAuth or SSO on another host, add each trusted authentication origin under `Allowed login origins` in settings. Paths are ignored; scheme, host, and effective port must match exactly. Leave the list empty for same-origin authentication.

Android System WebView performs TLS validation and stores the dashboard's browser session. Keep WebView updated on the kiosk device.

## Home Assistant MQTT discovery

Glance exposes the tablet screen as a brightness-capable MQTT light, plus a battery percentage and a charging sensor. It publishes retained Home Assistant discovery payloads, state, and availability/LWT. No helper entities, template YAML, or Home Assistant access token are required.

MQTT and the daily screen schedule run in the foreground kiosk service, independently from the dashboard Activity. Initial broker failures use exponential backoff, while established sessions use Paho automatic reconnect. Both retry loops stop while the tablet sleeps, so a wakeup alarm also retries, from the start until the first connection and again after a loss, after 1, 2, 4 and 8 minutes and then every 15 until the session is up. It is set like the keep-alive: an alarm clock with the display off where the alarm-clock keep-alive is on, otherwise an exact alarm, which Doze may deliver only every 9 minutes or so. An attempt still running on two such alarms in a row, as when a broker accepts the connection but never answers it, is abandoned and started again. Glance connects with MQTT 3.1.1 only, without Paho's fallback to 3.1, which Mosquitto and other current brokers support. Keep-alive pings are driven by wakeup alarms rather than a plain timer, so the broker session survives the tablet suspending with the screen off instead of dropping to the last will and marking the entity unavailable. The keep-alive is 15 minutes (30 with the alarm-clock keep-alive described under [Huawei and Honor tablets with the display off](#huawei-and-honor-tablets-with-the-display-off)) because some OEM builds (EMUI) deliver wakeup alarms only in five-minute batches on battery; as a result, with the 15-minute keep-alive the broker publishes the last will up to about 22 minutes after a tablet loses power or network (about 45 minutes with 30). In the other direction, a half-open connection (for example after a router restart) can take up to about 40 minutes to be noticed and reconnected (about an hour with 30, up to about 70 minutes with the display on), and Home Assistant commands do not reach the tablet until then.

1. Configure an MQTT broker and the MQTT integration in Home Assistant.
2. Create a dedicated, least-privilege broker login for the tablet.
3. Open Glance settings by tapping the top-right corner five times. A fresh installation asks you to create a PIN. An installation still using the legacy `1234` PIN must replace it on its next settings login.
4. Enable MQTT and enter the broker endpoint, username, and password.
5. Save. Glance applies the new configuration without an application restart.

Home Assistant discovers a `Glance Tablet` device with a `Screen` light entity, a `Battery` sensor, and a `Charging` binary sensor. The light supports ON/OFF, brightness `0..255`, and availability. Topics use a stable, randomly generated Glance device ID:

```text
homeassistant/light/glance_<device-id>/config
homeassistant/sensor/glance_<device-id>/battery/config
homeassistant/binary_sensor/glance_<device-id>/charging/config
glance/<device-id>/light/set
glance/<device-id>/light/state
glance/<device-id>/battery/state
glance/<device-id>/availability
```

Without Device Owner privileges, OFF uses a reversible soft-off (black overlay and window brightness zero); tapping the black screen or sending ON wakes it. As Device Owner, Glance uses `DevicePolicyManager.lockNow()` for hardware screen-off.

The optional schedule defines a daytime or overnight ON window. A manual MQTT command overrides the current state until the next scheduled transition. On Android 12 and newer, Glance requests exact-alarm access; when approximate alarms are selected, Android may deliver a transition later than its configured minute. Time, time-zone, package-update, and reboot events reschedule these alarms.

### Huawei and Honor tablets with the display off

On battery with the display off, EMUI's app hibernation freezes Glance about eight seconds after the screen goes dark, although Glance is the app on screen, and holds back its ordinary alarms until the display wakes or a charger is connected. Neither the foreground services, Device Owner, nor an exemption from battery optimization prevents it, and EMUI's own App launch settings do not list Glance. Without a workaround the broker drops the session and Home Assistant shows the tablet unavailable all night. Alarm clocks still wake Glance on time, so `Send the keep-alive as an alarm clock while the display is off`, in the MQTT section of the remote panel, sets the keep-alive that way for as long as the display stays off, and lengthens the keep-alive to 30 minutes. On a 3 GB Huawei tablet with Android 8 that kept the session up through every night on battery that was tested, with every ping on time. The switch is on by default only on Huawei and Honor tablets. A session lost while the display is off, for example when the broker restarts during a Home Assistant update or Wi-Fi drops, is retried the same way on an alarm clock until it reconnects. The diagnostic log records each connection and loss, each retry on that alarm (`MQTT retry alarm: reconnecting`, or `attempt in progress` when one was still running), and a keep-alive alarm that arrived late enough for the broker to have closed the session.

The switch has three costs:

- Android reports the keep-alive as the next alarm.
- With an alarm clock always less than an hour away, the tablet does not enter deep Doze while the display is off, so other apps on it run without Doze's limits too.
- The kernel keeps memory that only a reboot releases. On the test tablet the kernel's unreclaimable memory (`SUnreclaim`, see [Memory and scheduled restarts](#memory-and-scheduled-restarts)) grew during the nights the keep-alive woke Glance, and stayed flat during the day, on a night on the charger, and on nights when EMUI held Glance back. It grew while the processor stayed awake at night, which the frequent wake-ups made more likely: 23–28 MB a night over four nights with a 15-minute keep-alive, and 5 and 11 MB over two nights with 30 minutes. That is a finding from one tablet; the kernel's slab statistics are closed to apps, so the cause is unknown.

The 30-minute keep-alive also applies with the display on, so the broker publishes the last will up to about 45 minutes after the tablet loses power or network, and a half-open connection can take about an hour to be noticed, up to about 70 minutes with the display on, when EMUI can batch the ordinary alarm. A broker whose `max_keepalive` is set below 1800 seconds refuses such a connection, so the diagnostic log never records `MQTT connected`; Mosquitto's default allows it. With the switch on, also turn on `Reboot the tablet on a schedule` in the Memory section, once a week or every 2 weeks. The panel's kernel trend measures the pace on any tablet and suggests a reboot before it matters.

#### Commands while the display is off

On some EMUI tablets the session does not survive the freeze: the broker logs the connection `closed by client` seconds after the screen goes dark, and again after each keep-alive wakes Glance for long enough to reconnect. Home Assistant then shows the tablet unavailable for most of the night, and a command it sends meanwhile, such as turning the screen on, cannot reach Glance until it next wakes.

Glance therefore connects with a persistent session (`clean session` off, under its stable client ID). The broker keeps its subscriptions while it is away and queues the QoS 1 commands Home Assistant sends, then hands them over, in order, on the next connection. A command can arrive late, but it is no longer lost.

MQTT 3.1.1 has no message expiry, so a command is as late as Glance's absence is long: minutes between wakeups, hours if the tablet was off the network or powered down. After such a gap the broker hands over every command it queued at once, up to its `max_queued_messages` (1000 in Mosquitto), so the screen may turn on and off a few times before it settles in the last state Home Assistant asked for. To bound that, set `max_queued_messages` low (a handful is plenty for one tablet) and `persistent_client_expiration` (for example `1d`) in Mosquitto.

When a settings save switches MQTT off or moves it to another broker, Glance first leaves all its subscriptions in the session, and when only the discovery prefix changes, the old `<prefix>/status` one, so the broker stops queueing for them. Clearing Glance's data or reinstalling it gives it a new device ID, which leaves the old session, still subscribed to the old command topic, without an owner; so do saves made while Glance is disconnected, below. The session itself then stays on the broker, empty, until `persistent_client_expiration`, or until a connection that only removes discovery entries, made with `clean session` on, ends it. A save made while Glance is disconnected cannot leave the subscriptions; with MQTT switched off the queued discovery removal ends the session on the next connection to the same broker.

To keep the delay short, Glance also wakes itself while the display is off, at the intervals set in the MQTT section of the remote panel:

- `Check for commands with the display off`, schedule ON window: every minute by default on Huawei and Honor tablets, whose session the freeze closes. Elsewhere the session normally survives the display going off and commands arrive at once, so the default is `With the keep-alive only`. Without a screen schedule this one applies all day.
- The same for the schedule OFF window: `With the keep-alive only` by default, as before, so up to 15 or 30 minutes.

Each wakeup reconnects a session that is down, or publishes an empty, unretained QoS 1 message to `glance/<id>/probe`, which nothing reads, to test one that looks up, and drops and reconnects it if the broker does not answer within 10 seconds. It holds a wake lock for up to 20 seconds, released 2 seconds after the session is known to be up, is an alarm clock where the keep-alive switch above is on, and is cancelled while the display is on. An interval no shorter than the keep-alive does nothing of its own. When the display stays off across a schedule transition into a window with an interval, the first wakeup comes at the transition. Without the alarm clock switch the wakeups are ordinary exact alarms, which Android's Doze lets through only every few minutes on battery and counts together with the keep-alive's, so keep intervals there at 10 minutes or more. Recovery builds do not wake. A broker with an ACL must let Glance publish to `glance/<id>/probe`, or simply `glance/<id>/#`: Mosquitto acknowledges a denied publish anyway, but a broker set to disconnect on a denied publish, such as EMQX with `authorization.deny_action = disconnect`, would drop the session at every wakeup. Every wakeup costs battery and, on the test tablet, frequent wakeups also made the kernel memory above grow faster, so with a short interval in a long screen-off stretch also schedule tablet reboots. The diagnostic log records `MQTT wake: reconnecting` and a probe that failed or went unanswered.

### Memory and scheduled restarts

On some older tablets the graphics driver keeps a little memory every time a page redraws and
gives it back only when Glance's process ends. Measured on a 3 GB Huawei tablet with Android 8,
the Mali GPU driver kept about 40 MB a day while a photo slideshow with a blurred backdrop played
on the idle screen; neither reloading the pages, nor recreating every WebView, nor a fresh EGL
context released it. Once memory runs out, Android closes Glance, which then starts again.

Glance never restarts itself on its own judgement. The **Memory** section, on the tablet and in the
remote panel, shows what it measured and lets you schedule restarts:

- **Memory trend.** Glance follows its allocated native heap all the time, whether the diagnostic
  log is on or not; while the display is powered off, the samples pause. Once it has run for about
  13 hours, at least 9 of them with the screen on, then once a day and before each scheduled
  restart, it compares the start, middle and end of the last day, using hourly minimums and leaving
  out the first hour after a start. A tablet whose display is powered on for less than 9 hours a day
  gets no verdict. Growth of 20 MB or more that builds up over the day, rather than in one step, is
  reported as growing. The remote panel then shows a warning above every section, until a later
  check finds the heap stable or restarts are scheduled at least as often as suggested. Only the
  result is stored; the samples stay in memory. Without Device Owner, "off" is a black overlay on a
  display that stays powered, so the samples continue.
- **Suggestion.** While the heap keeps growing, Glance suggests the longest interval on offer that
  keeps the growth under 100 MB at the measured pace. It is only a suggestion.
- **Scheduled restart**, off by default: every day, every 2 or 3 days, or once a week. The interval
  counts from Glance's last start, so a restart that Android forced counts too.

If you notice Glance restarting unexpectedly, or the trend keeps growing, schedule restarts.

- With the screen schedule on, the restart runs 15 minutes after the screen turns off (or halfway
  through a shorter OFF window), so nobody sees it.
- Without one, it runs at the configured quiet time, 03:30 by default.
- If the screen is on at that moment, it waits until the idle screen is showing or nobody has
  used the tablet for 10 minutes, and it is skipped for the night after three hours of use.

The restart takes a few seconds. With the screen on, the display goes dark meanwhile and comes back
with the dashboard. A screen turned on manually during the OFF window stays on, and the `Screen`
light keeps reporting ON throughout; Home Assistant only sees the tablet briefly unavailable while
MQTT reconnects. The restart needs Device Owner, because only then may Glance bring its dashboard
back from the background. Without Device Owner, Glance reloads every page at that time instead, the
idle screen included even while it is on screen; that refreshes the pages but does not release the
memory.

#### Kernel memory and tablet reboots

The system itself can also keep memory that no app gets back. On the same tablet the kernel's
unreclaimable slab memory (`SUnreclaim` in `/proc/meminfo`) grew by a few megabytes a day. After 236
days without a reboot it held 1.47 GB, over half of the RAM, and any ordinary burst, such as a charger
connection, made Android close Glance while it was on screen, although Glance's own memory was
stable. Restarting Glance does not release this memory; only rebooting the tablet does.

The Memory section therefore also shows:

- **Kernel memory**, read when the page opens, as megabytes and as a share of the RAM.
- **Kernel trend**, the daily pace over up to the last 7 days. Each day since boot counts with the
  lowest of its hourly minimums, leaving out the first hour after boot, the day still running, and
  days with fewer than 6 hours of samples. The pace is the median change between every pair of
  those days, so it needs 3 of them first. The hourly minimums are stored, at most one write an
  hour, so a restart of Glance keeps them; a reboot starts them over.
- **Device uptime.**
- **Tablet reboot.** Once the kernel holds 40% of the RAM, Glance suggests rebooting the tablet,
  and the remote panel shows a warning above every section. Before that it suggests a reboot once
  the measured pace reaches the 40% level within 30 days, and otherwise says how far away it is.
  On the test tablet the 40% level comes about two months before the level at which Android began
  closing Glance. Glance does not reboot the tablet on its own judgement; once reboots are scheduled
  in time for the advice, the Memory section says so and the panel drops the warning.
- **Scheduled tablet reboot**, off by default: once a week, every 2 weeks, or every 30 days. The
  interval counts from the tablet's last start, whoever rebooted it.

The scheduled reboot runs on the same nightly alarm as the restart, at the same time and under the
same conditions: 15 minutes after the scheduled screen-off or at the quiet time, postponed while the
tablet is in use, and skipped for the night three hours after its time. On a night both are due, the
reboot replaces the restart, since it restarts Glance too. Only a Device Owner can reboot the tablet
(`DevicePolicyManager.reboot`); without it the option is shown as unavailable. Weekly reboots also
count as weekly restarts for the memory trend's suggestion.

This nightly alarm and the scheduled screen-on are set as alarm clocks, which Android shows as the
next alarm. With the display off EMUI 8 can hold back ordinary alarms of Glance until morning (see
[Huawei and Honor tablets with the display off](#huawei-and-honor-tablets-with-the-display-off)); an
alarm clock is still delivered on time. A nightly alarm that arrives after the OFF window has ended,
or three hours or more after its time, is skipped for the night and recorded in the diagnostic log,
rather than restarting or rebooting a tablet that is back in use in the morning.

After the reboot the tablet comes back to the dashboard in lock task mode on its own, usually within
a minute or two. It keeps the screen state it was asked for before the reboot instead of applying
the schedule again: inside the OFF window the display turns off again once the tablet is up, and a
screen turned on manually during the OFF window stays on. The `Screen` light reports that state, and
Home Assistant sees the tablet unavailable while it boots. If Android refuses the reboot, for
example during a phone call, or the tablet has not begun to shut down three minutes later, Glance
restarts its process instead and records why in the diagnostic log. A screen lock that asks for a
PIN or pattern after a reboot keeps the tablet from coming back, so a kiosk that reboots on a
schedule must not have one.

The idle screen's WebView is drawn straight onto the window, without an offscreen layer, which would
add a full-screen texture and a compositing pass to every frame of a slideshow that plays all day.

### Keeping the battery healthy

A tablet held at 100% on a permanent charger ages its battery quickly. The `Battery` sensor reports the charge level as a percentage, which is what a Home Assistant automation needs to switch a smart plug and keep the charge inside a window such as 40–80%. `Charging` reports whether the charge is actually rising, so a charger that a vendor charge limit or a high temperature has paused is visible rather than hidden. Both are published retained on every change, so Home Assistant has a value immediately after a restart.

Because the charger is then switched while the tablet is in use, Glance also protects the screen schedule from it. Android lights the display up when power is connected or disconnected, and the kiosk's stay-awake-while-charging policy would otherwise keep it lit until the next scheduled transition. During a scheduled OFF window Glance disables that policy and turns the display back off after a charger event, so an overnight charge cycle does not light up the room.

MQTT passwords are encrypted at rest with an Android Keystore AES-GCM key. Encryption at rest does not protect plain MQTT traffic in transit.

## Self-hosted updates

A wall-mounted tablet does not have to come down for every change. Glance can check an update
manifest that **you** publish, verify it, and install it silently as Device Owner.

There is no project-operated update service and no default URL; update checks are disabled until
you configure one. The signing key stays on your machine — continuous integration only produces the
unsigned artifact, because building needs x86-only Android tools while signing needs nothing but a
JVM. That split also keeps the machine holding your key from ever running Gradle or a third-party
build dependency.

```sh
cd tools/updater
mkdir -p keys && cp /path/to/glance-release.jks keys/
printf '%s' 'your-keystore-password' > keys/keystore-password
$EDITOR compose.yml          # set GLANCE_REPO and GLANCE_PUBLIC_URL
docker compose up -d
```

Then set `Update manifest URL` in settings, on the tablet or through the remote configuration
panel, to `http://<host>:8080/glance-update.json`. Glance checks hourly and installs a build only
when its `versionCode` is higher, its checksum matches, and it is signed by the certificate that
signed the running installation. Turn automatic installation off to keep checking and report an
available build without installing it; the settings pages then offer a separate install button.
`Check for updates now` skips the hourly wait after you publish a build. The image runs on both x86
and a Raspberry Pi.

Android cannot downgrade a package, so a bad build is recovered by publishing a higher
`versionCode`, not by rolling back. See [the full procedure](docs/self-hosted-updates.md) for the
manifest format, the failure guards, and the security model.

## Privacy

Glance has no analytics, advertising, telemetry, or project-operated backend. Configuration stays on the device. Dashboard pages and MQTT brokers are endpoints selected by the user, and their own privacy policies apply. See [PRIVACY.md](PRIVACY.md) for details.

## Testing

Run the same checks as CI:

```sh
./gradlew testDebugUnitTest lintDebug assembleDebug assembleRelease
```

Device Owner, boot, screen-off, exact-alarm, and vendor battery-management behavior should also be tested on real hardware before deployment.

## Contributing and security

Contributions are welcome; read [CONTRIBUTING.md](CONTRIBUTING.md). Report suspected vulnerabilities privately according to [SECURITY.md](SECURITY.md), never in a public issue.

## License

Glance is licensed under the [MIT License](LICENSE). Direct dependency licenses are summarized in [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md).
