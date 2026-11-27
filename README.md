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

Settings (top-right): device name, confirm-code on/off, keep screen on, light/dark/system theme.

### Speed and large files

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
app/src/main/java/com/fastshare/app/MainActivity.kt   all app logic
app/src/main/res/layout/activity_main.xml             screen layout
app/src/main/AndroidManifest.xml                      permissions, Share-menu support
.github/workflows/build-apk.yml                       CI build
```
