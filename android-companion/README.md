# Lumen Link

Open Lumen Link on the same Wi-Fi network as the headset. Choose the headset,
then enter its six digits or scan the QR code. Approve the pairing inside the
headset. Subsequent sessions reconnect with the enrolled certificate pins.

For standard casting, tap **投屏到头显** and approve the Android capture dialog.
The Dock can open launchable phone apps during the capture. Enable accessibility
for input and notification access for notification sync. Android controls
background activity starts, protected content and sensitive notification redaction.

For independent application displays, start Shizuku on the phone using wireless
debugging, then enable **多窗独立虚拟屏** and approve the Shizuku permission.
The optional local service runs as shell, creates at most two non-secure
displays, and accepts only launcher packages and encoder surfaces. The Wi-Fi
business connection continues to use mutual TLS. Disable the mode to release
its displays. Standard capture uses Android's own consent dialog.

Select files in Lumen Link or use **分享 → 发送到头显** from another app. Each
file requires headset approval. Open the copy notification to receive approved
clipboard text. Clipboard contents and transfer credentials stay out of notices.

Build with Android SDK platform 36, Build Tools 35.0.0 and a JDK:

```sh
./build-apk OUTPUT_DIRECTORY
```

Set `ANDROID_SDK_ROOT`, `LINK_KEYSTORE` and `LINK_KEY_PASSWORD` in the build
environment. The first build caches digest-locked ZXing core and Shizuku API
libraries in the output directory. Subsequent builds reuse this cache offline.
The signed output is `lumen-link.apk`. Clearing app data requires a new pairing.
