# iDroid Air

Lightweight **Kotlin + Jetpack Compose + Material 3 + Gradle** Android shell for running unmodified iOS (`iPhone14,7`), iPadOS (`iPad14,1`), macOS (`MacBookAir10,1`), and watchOS (`Watch7,1`) guests natively on arm64 Android, engineered for **2 GB RAM** and **low-storage** devices.

## Key Features

- **Adaptive Air Memory Engine (`AirProfile` / `RamTier`)**: Automatically detects total device RAM (`<= 2800 MiB` -> **2 GB Ultra Air**, `<= 4600 MiB` -> **4 GB Balanced Air**, `> 4600 MiB` -> **8 GB+ Standard**) and applies tailored limits with full manual override and instant reset in Settings:
  - 30 Hz refresh cap, 2× scale (`346 pt` iPhone viewport), and `1440 px` Mac external panel cap on 2 GB devices
  - Static crisp Air boot splash and flat lightweight Watch bezel options to avoid heavy canvas/3D allocation overhead
  - Low-memory single-stream Camera2 capture reuse (`cameraLowMemReuse`)
  - Low-buffer HTTP downloads (2 parallel connections, 512 KiB worker / 2 MiB CRC buffers) and `onTrimMemory` idle surface bitmap release
  - `--guest-env IDROID_AIR_LOW_RAM=1` signaled to the guest runtime when in 2 GB Air mode
- **Low-Storage Firmware Pipeline & Cleaner**:
  - Supports zero-copy local IPSW selection via Android's Document Picker (`-local-ipsw-socket`) and resumable Apple CDN downloads
  - Automatically purges large `.aea`, `.dmg`, `.part`, `.chunks`, and `.inflated` firmware archives after preparation (retaining only the DeviceTree file)
  - Live storage breakdown (`StorageCleaner`) and one-tap **Clean archives & caches** action in Settings
- **Full Guest Hardware & System Bridges**:
  - Metal-to-Vulkan GPU host launcher + CPU fallback (`Gpu`)
  - Audio playback (`AudioLink`), speaker volume sync (`VolumeLink`), haptic waveform relay (`HapticLink` / RichTap), motion sensors (`MotionSensors`), battery/charger state (`BatteryLink`), flashlight (`TorchLink`), camera frames (`CameraLink`), macOS HID/IME controls + Presentation secondary display (`MacControls` / `MacExternalDisplay`), IPA installer & history (`Installer` / `InstallActivity`), guest clipboard (`GuestClipboard`), and network diagnostics (`NetworkCheck`).

## Building

Open in Android Studio or build a debug APK with Gradle:

```sh
./gradlew :app:assembleDebug
```

## License

iDroid Air is free software licensed under the **GNU General Public License v3.0 or later** ([LICENSE](LICENSE)). See **Settings → Licenses** inside the app for component notices.
