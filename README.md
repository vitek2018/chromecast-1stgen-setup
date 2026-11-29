# Chromecast Setup (1st gen)

A small Android app that sets up a factory-reset Chromecast without the Google Home app. It uses the local setup API that the Chromecast itself serves over its setup hotspot.

## How the old setup worked

A Chromecast that hasn't been set up broadcasts an open Wi-Fi network called `ChromecastXXXX`. When you join that network, the Chromecast is at `192.168.255.249` and serves an HTTP API:

| Step | Request |
|---|---|
| Device info + RSA public key | `GET :8008/setup/eureka_info?options=detail` |
| Start a Wi-Fi scan | `POST /setup/scan_wifi` |
| Get the scan results | `GET /setup/scan_results` → `[{ssid, bssid, signal_level, wpa_auth, wpa_cipher}]` |
| Set the name and opt-ins | `POST /setup/set_eureka_info {"name": "...", "opt_in": {...}}` |
| Send the Wi-Fi credentials | `POST /setup/connect_wifi {ssid, wpa_auth, wpa_cipher, bssid, signal_level, enc_passwd}` |
| Save the Wi-Fi network | `POST /setup/save_wifi {"keep_hotspot_until_connected": true}` |

`enc_passwd` is the Wi-Fi password encrypted with RSA (PKCS#1 v1.5 padding) using the device's `public_key`, then base64-encoded. The app accepts the key in either X.509 or PKCS#1 form. If port 8008 doesn't answer, it falls back to HTTPS on port 8443, which accepts the device's self-signed certificate. That fallback only applies to the setup address.

## Using it

1. Factory-reset the Chromecast by holding its button for about 25 seconds. Wait for the setup screen on the TV.
2. Open the app and tap **Join Chromecast hotspot**, then approve Android's prompt. On Android 9 or older, join `ChromecastXXXX` in Settings first, then tap **Use current Wi-Fi**.
3. Tap **Read device info**. The log should show `public_key=present`.
4. Tap **Set name & timezone**. This step is optional.
5. Tap **Scan for networks**, pick your Wi-Fi, enter the password, and tap **Connect**.
6. The hotspot disappears once the Chromecast joins your Wi-Fi. Reconnect your phone to your home Wi-Fi and cast from any app that supports casting.

The **Advanced** section can send any request to the device, and the log shows every request and response, which helps when something fails.

## Known limits

- If Google's servers refuse the device after it joins your Wi-Fi (for example, it can't get an update or a valid certificate), no local setup app can fix that.
- The 2.4 GHz band only: the 1st gen Chromecast can't see 5 GHz networks.
- WPA3-only networks won't work. Use WPA2 or a mixed WPA2/WPA3 mode.

## Building

You need Android Studio, or JDK 17 plus the Android SDK (platform 34). Open this folder in Android Studio and choose *Build › Build APK(s)*. From the command line, run `gradle assembleDebug` once Gradle 8.7 is installed. The APK will be at `app/build/outputs/apk/debug/app-debug.apk`.
