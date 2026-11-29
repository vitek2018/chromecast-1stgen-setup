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

## Using the APK

### What you need

- An Android phone running Android 6.0 or newer. Android 10 or newer is easiest, because the app can join the Chromecast's Wi-Fi by itself.
- A 1st gen Chromecast that has been factory reset. To reset it, hold its button for about 25 seconds while it's plugged in, until the light blinks. The TV then shows the setup screen with a name like `Chromecast1234`.
- A **2.4 GHz** Wi-Fi network that uses WPA2. The 1st gen can't see 5 GHz networks.

### Install

1. On your phone, open the [latest release](https://github.com/vitek2018/chromecast-1stgen-setup/releases/latest) and download `chromecast-setup-v1.0-debug.apk`.
2. Open the downloaded file. If Android blocks it, allow your browser or file manager to **install unknown apps** when Android asks, then tap **Install**.
3. If Play Protect warns about an unrecognised app, tap **More details › Install anyway**. It warns because the APK is signed with a debug key instead of being published on the Play Store.
4. Open **Chromecast Setup** and tap **Allow** when it asks for location access. Android only lets apps find and join nearby Wi-Fi networks with that permission.

You can also install it from a computer with USB debugging on:

```
adb install chromecast-setup-v1.0-debug.apk
```

### Set up the Chromecast

Work down the screen from top to bottom:

1. **Step 1 · Connect**: tap **Join Chromecast hotspot**. Android shows a "Connect to device" dialog. Pick the `Chromecast…` network and tap **Connect**. The status line at the top then shows the device's name and firmware.
   - On Android 9 or older, open Android's Wi-Fi settings first and join the `Chromecast…` network manually. If Android says it has no internet, choose to stay connected. Then return to the app and tap **Use current Wi-Fi**.
2. **Step 2 · Device info**: tap **Read device info**. The log should show `public_key=present`.
3. **Step 3 · Name**: type a name, such as `Living Room TV`, and tap **Set name & timezone**. This step is optional. The timezone comes from your phone.
4. **Step 4 · Home Wi-Fi**: tap **Scan for networks** and wait about 5 seconds. Pick your network from the drop-down list.
   - For a hidden network, type its name in the SSID field and pick its security type instead.
5. Enter your Wi-Fi password and tap **Connect Chromecast to this Wi-Fi**.
6. Within about 10 to 30 seconds, the Chromecast's hotspot shuts down and the log says *"Lost contact with the Chromecast. That usually means it joined your Wi-Fi."* The TV should show **Ready to cast** with the name you chose.
7. Reconnect your phone to your home Wi-Fi. The Chromecast now appears in the Cast menu of YouTube, Netflix, Chrome, and other apps.

### Troubleshooting

| What you see | What to do |
|---|---|
| "Hotspot not found / request cancelled" | Make sure the TV is on the setup screen and the phone is within a few metres. If the network has a different name, enter its start in **Hotspot name starts with**. |
| `unreachable` / `ENONET` in the log before setup | The phone dropped the Chromecast's Wi-Fi because it has no internet. Tap **Join Chromecast hotspot** again, or turn off mobile data while setting up. |
| "Still on the hotspot after 45 s" | The password or security type was probably wrong. Check the password and tap **Connect** again. |
| Your network isn't in the list | It's probably 5 GHz-only. Turn on the router's 2.4 GHz band, or set its security to WPA2 or WPA2/WPA3 mixed. |
| The TV goes back to the setup screen | The Chromecast couldn't join your network. Run step 4 again. |
| The Chromecast joins, but it doesn't appear in the Cast menu | Make sure your phone is on the **same** Wi-Fi network. Guest networks and "AP isolation" stop the phone and the Chromecast from seeing each other. |

The log at the bottom of the screen shows every request and response, and you can select and copy its text. The app also writes it to logcat under the tag `CCSetup`, so `adb logcat -s CCSetup` shows it on a connected computer. Include it if you open an issue.

**Advanced**: this section sends any request to the device's `/setup` API, which helps with debugging. **Saved networks** lists the Wi-Fi networks the Chromecast remembers, and **Reboot Chromecast** restarts it.

## Known limits

- If Google's servers refuse the device after it joins your Wi-Fi (for example, it can't get an update or a valid certificate), no local setup app can fix that.
- The 2.4 GHz band only: the 1st gen Chromecast can't see 5 GHz networks.
- WPA3-only networks won't work. Use WPA2 or a mixed WPA2/WPA3 mode.

## Building

You need Android Studio, or JDK 17 plus the Android SDK (platform 34). Open this folder in Android Studio and choose *Build › Build APK(s)*. From the command line, run `gradle assembleDebug` once Gradle 8.7 is installed. The APK will be at `app/build/outputs/apk/debug/app-debug.apk`.
