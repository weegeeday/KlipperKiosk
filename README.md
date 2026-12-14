# KlipperKiosk

Multi-printer Android 6+ (API 23) kiosk app for Klipper and Moonraker tablets. Built with a native Android KlipperScreen-style UI, mDNS hostname resolution, reboot-proof Device Owner Lock Task Mode, Sleep Mode, IR blaster support, and a PIN-protected LAN Remote Management API.

## Features

- **Native Moonraker UI**: Talks directly to Moonraker REST endpoints (`/printer/objects/query`, `/printer/gcode/script`, `/server/files/list`, `/server/gcode_store`, `/server/webcams/list`) without running a heavy WebView.
- **Multi-Printer Top Tabs**: Switch between multiple Klipper printers from the top tab bar (configured in `src/config/sites.ts` or at runtime via the PIN-protected Settings dialog).
- **Native mDNS Resolution & Advertising**:
  - Resolves `.local` printer hostnames (`224.0.0.251:5353`) with cached IP fallback on Android 6.
  - Advertises the tablet itself as `klipper-kiosk.local`.
- **Reboot-Proof Kiosk Mode**: Device Owner Lock Task Mode (`KioskDeviceAdminReceiver`), persistent Home launcher, `BootReceiver`, immersive fullscreen, and no status/navigation bars.
- **Sleep Mode**: Auto-sleeps after inactivity (default 5 minutes, configurable), pauses Moonraker polling, dims to minimum brightness with a black tap-to-wake screen, and allows the LCD to power off so the tablet can recharge.
- **Remote Management & IR Blaster API**: Local HTTP JSON API on port `8765` protected by the Settings PIN (default `1234`). See [REMOTE_API.md](./REMOTE_API.md).

## Configuring Printers

Edit `src/config/sites.ts`:

```ts
export const DEFAULT_SITES: KioskTab[] = [
  { id: 'site-1', title: 'Farz', url: 'http://pi-klipper.local' },
  { id: 'site-2', title: 'Klip', url: 'http://pi-klipper2.local' },
  { id: 'site-3', title: 'Ender', url: 'http://pi-ender.local' },
];
```

`npm run build && npx cap sync android` exports `sites.ts` to `android/app/src/main/assets/public/sites.json`.

## Building & Deploying via ADB

```powershell
npm install
npm run build
npx cap sync android
cd android
.\gradlew assembleDebug
adb install -r app\build\outputs\apk\debug\app-debug.apk
```

### Enable Reboot-Proof Device Owner Kiosk Mode (One-Time Setup)

Ensure no user accounts are signed in on the tablet, then run:

```powershell
adb shell dpm set-device-owner com.klipperkiosk.app/.KioskDeviceAdminReceiver
adb shell am start -n com.klipperkiosk.app/.MainActivity
```
