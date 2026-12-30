# GREYSKULL Remote — Android App (Galaxy S24 Ultra)

Native Android WebView wrapper for **GREYSKULL Remote v2.0** with:
- Automatic `RECORD_AUDIO` permission grant (locked to your configured server host only)
- Private on-device storage of your Tailscale HTTPS URL (press Back to change URL anytime)
- Fullscreen dark UI with mouse touchpad, keyboard injection, phone mic streaming, PowerShell, and Blender 5.3 preview

## Build the APK (2 Ways)
1. **Android Studio (Local):** Open this folder in Android Studio -> **Build -> Build Bundle(s) / APK(s) -> Build APK(s)**.
2. **Zero-Install Cloud Build (GitHub Actions):** Push this folder to a private GitHub repo -> open **Actions -> Build GREYSKULL Remote APK -> Run workflow** -> download `GREYSKULL-Remote-APK` -> install `app-debug.apk` on your Galaxy S24 Ultra.

## Encrypted Nepal <-> Qatar Setup
1. Install **Tailscale** on GREYSKULL (`winget install Tailscale.Tailscale`) and on your Galaxy S24 Ultra (Play Store).
2. On GREYSKULL, run `start_greyskull_admin.bat` and then run:
   ```powershell
   tailscale serve --bg 8765
   ```
3. Paste the `https://greyskull.<your-tailnet>.ts.net` URL into the app on first launch and unlock with your 6-digit PIN (which locks GREYSKULL to your S24 Ultra only).
