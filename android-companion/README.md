# 灵犀手机互联

The companion uses the Android SDK and platform APIs. Its runtime dependencies
are provided by Android. An enabled session keeps a visible stop notification.
Discovery and TLS sockets use a Wi-Fi network. The phone identity is generated
in Android Keystore. Reinstallations with cleared data require a new pairing.

Set `ANDROID_SDK_ROOT`, `LINK_KEYSTORE` and `LINK_KEY_PASSWORD` for your private
APK signing key. Run `./build-apk OUTPUT_DIRECTORY` with platform android-36,
Build Tools 35.0.0 and a JDK on PATH. The output is `lumen-link.apk`.
Install it using the system package installer or development USB tooling.
The application itself uses no ADB service or root privileges.

Start discovery in the companion after enabling 手机互联 in headset settings.
Choose the headset, enter the code shown there and approve its spatial card.
Grant screen sharing for each capture session. Android's accessibility and
notification settings control input and notification access separately. Text
entry is limited to the focused editable field of the selected app. Protected
notifications are subject to Android's redaction policy.
