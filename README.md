# ⚡ FastShare

Fast file sharing between two Android phones, no internet and no cables.
It uses Google's **Nearby Connections** API: phones find each other over Bluetooth,
then the data moves over **Wi-Fi Direct / hotspot**, the same idea SHAREit uses.
Typical speeds are many MB/s, versus a few hundred KB/s over plain Bluetooth.

## How to use

1. Install the APK on both phones.
2. Phone A: tap **Receive**. Phone B: tap **Send** and pick phone A from the list.
3. Both phones show a code. Check it matches and tap **Accept**.
4. Once connected, choose **Photos & videos**, **Files** or **Text / link**
   (or use the Android **Share** menu → FastShare). Both phones can send to each other.
5. Received files are saved to **Downloads/FastShare**. Tap **Open** on a finished
   transfer to view it, or **Cancel** to stop one in progress.

The app has three tabs: **Share** (connect and send), **Activity** (live speed graph, running
transfers, paused downloads and a history of everything you sent or received) and **Settings**
(device name, max speed, pairing code, keep screen on, light/dark theme, Material You colours, storage).

### Web share (open the phone's files from any browser)

On the main screen tap **Web share**, optionally choose a folder to share, and tap **Start sharing**.
The phone shows an address such as `http://192.168.1.23:8080`, a **QR code** and a **PIN**.
On a PC, tablet or other phone on the same Wi-Fi (or connected to this phone's hotspot) type the
address in a browser (or scan the QR code) and enter the PIN.

- Browse the chosen folder, filter, sort, download files (resumable) and preview images, video, audio and PDFs.
- Upload files from the browser; they are saved in Downloads/FastShare on the phone.
- A wrong PIN is rate limited; the PIN is new every time you start. It stops after 30 minutes without
  activity, or when you tap Stop. Only use it on networks you trust: the connection is plain HTTP.
- Some routers (guest or public Wi-Fi) block devices from reaching each other. Use the phone's hotspot then.

### Sharing apps

Once connected, tap **Apps**, tick the apps you want and tap **Send**. On the other phone, tap
**Install** on the finished transfer. Android asks once to allow FastShare to "Install unknown apps".

- Apps made of one APK are sent as `.apk`; most modern apps are split into several APKs, so
  FastShare zips them into one `.apks` bundle and installs it as a unit.
- Bundles contain the splits for the *sender's* phone (CPU type, screen density). If the other phone
  differs, Android may refuse the install.
- Some apps need Google Play or an account, and Android shows its own confirmation screen.
  Only share apps you are allowed to share.

### Resume for big files

Files of 64 MB or more are sent in 32 MB pieces. Every piece is checked (CRC) and appended to a private
partial file on the receiving phone. If the connection drops, the phone is switched off or you cancel the
connection, the partial file is kept. Connect again and send the same file (queued files are re-sent
automatically): the receiver reports how much it already has and the sender continues from there.

- Works when the sender sends the *same* file again (same name, size and modification time).
- Both phones need this version; with an older FastShare the transfer falls back to the old method.
- The receiver briefly needs room for the partial file *and* the final copy (about 2x the file size).
- Paused downloads are listed in the Activity tab, expire after 7 days and can be deleted in Settings.
- Cancelling a transfer on purpose discards what was received.

### Speed and large files

The speed shown on a transfer is the speed over the last couple of seconds. The link is chosen by
Google's Nearby service; about 4-5 MB/s is typical of a 2.4 GHz Wi-Fi link. Keep the phones close
together and turn off battery saver on both.

- **Turn Wi-Fi ON on both phones** (you do not need to be connected to a network).
  Bluetooth only finds the other phone; the data moves over a direct Wi-Fi link.
  If Wi-Fi is off, the link stays on Bluetooth and large files crawl. FastShare now checks
  this before starting and shows "⚡ Fast link" or "⚠ Slow link" once connected.
- **Max speed mode** (Settings, on by default) allows the direct Wi-Fi link. Your internet
  may pause while connected.
- Files are sent **one at a time** for stability. If the connection drops, unfinished files
  are queued and sent automatically when you reconnect; failed files get a **Retry** button.
- A notification and wake/Wi-Fi locks keep transfers running with the screen off.
- Large received files take a moment to be copied to Downloads after the transfer.
- Nearby's temporary copies of received files are now deleted after saving (they used to waste space on Android 10+).

**Permissions:** the app asks for *Location* and *Nearby devices*. Google's Nearby service
requires location permission to discover phones; FastShare never reads or stores your location.

## Requirements

- Android 7.0+ (API 24) on both phones
- **Google Play Services** on both phones (Nearby Connections depends on it,
  so phones without Google services, e.g. newer Huawei, will not work)
- Bluetooth, Wi-Fi and (on Android 12 and older) Location switched **on**

## Build with GitHub Actions

1. Push this folder to a GitHub repo (`main` or `master` branch).
2. Open the **Actions** tab → **Build APK** → open the latest run.
3. Download the **FastShare-apk** artifact. It contains `FastShare-debug.apk` and `FastShare-release.apk`.
4. Optional: push a tag like `v1.0.0` to also publish the APKs as a GitHub Release.

### Optional: sign with your own key

Without secrets the release APK is signed with the debug key, which is fine for
your own phones. To use your own key, add these repository secrets:

| Secret | Value |
| --- | --- |
| `KEYSTORE_BASE64` | `base64 -w0 my-release.jks` |
| `KEYSTORE_PASSWORD` | keystore password |
| `KEY_ALIAS` | key alias |
| `KEY_PASSWORD` | key password |

Note: an app signed with a different key can't be installed over an existing one;
uninstall the old version first.

## Build locally

```bash
./gradlew assembleDebug     # → app/build/outputs/apk/debug/app-debug.apk
```

Requires JDK 17 and the Android SDK (platform 35).

## Project layout

```
app/src/main/java/com/fastshare/app/MainActivity.kt   screens, Nearby connection, transfers
app/src/main/java/com/fastshare/app/ResumeCore.kt     chunking / resume protocol (pure Kotlin)
app/src/main/java/com/fastshare/app/History.kt        history list storage
app/src/main/java/com/fastshare/app/Views.kt          radar animation and speed graph
app/src/main/res/layout/activity_main.xml             the three tabs
app/src/main/AndroidManifest.xml                      permissions, Share-menu support
.github/workflows/build-apk.yml                       CI build
```
