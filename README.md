# SunFlasher

Allwinner recovery toolbox for Android 9+. A rooted Android phone can host a connected Allwinner tablet. SunFlasher provides FEL scanning, ADB and fastboot tools, offline IMAGEWTY extraction, and a removable-SD image writer with read-back verification. Use only on devices and cards you own or manage. Writing a card or flashing partitions can erase data.

**Status: proof of concept, in development.** USB host/peripheral role switching and device detection are known trouble spots. Use root or an active temporary-root session on the Android host for device operations. A successful build does not mean a tablet has been detected or flashed successfully.

## What’s new in 1.2.2

- The SD Card tab can detect external cards on phones where the slot appears as `mmcblk0` or reports a non-removable flag. It checks which disk backs Android storage instead of relying on the device name alone.
- **Copy scan report** explains which disks were found, why they were included or excluded, and whether root access failed.

## USB troubleshooting

- In **FEL → Scan**, only the Allwinner FEL USB ID `1f3a:efe8` counts as a match. Ordinary Android phones can show up as `USB seen`, but won't be labeled FEL.
- The Android device running SunFlasher must be the USB **host**. The attached target must be the **peripheral**. If both negotiate host, the app won't get a device to open. Use a data-capable host-side OTG adapter and a known-good cable.
- Run **USB diag** and compare with Moto Flasher using the **same** host, cable, target, and mode. If Android sees the target but the FEL scan doesn't match, that rules out host-role negotiation as the cause in that setup. ADB and Fastboot are separate tabs: enable and authorize USB debugging for ADB; use bootloader mode for Fastboot.
- Root is used to open the FEL transport after the device is found. It doesn't make the USB bus enumerate or turn a normal phone into a FEL target.

Bundled adb, fastboot, and their Android libraries originate with the supplied project; the APK build packages them but doesn't rebuild them. FEL reference: sunxi-tools. Firmware format reference: awimage.

## Build an APK

Run **Actions → Build APK → Run workflow**. Open the completed run and download the **sunflasher-test-apk** artifact.

To build locally on Linux, install JDK 21, Android SDK Platform 34, Build Tools 34.0.0, Python 3, and the Kotlin 2.2.21 compiler. Set `ANDROID_HOME` (or `ANDROID_SDK_ROOT`) and `KOTLINC_HOME`, then run `bash build-apk.sh`. The script runs the JVM tests and writes `build/SunFlasher-test.apk`.

These APKs use a fresh test signing key and won't update an installed copy signed with a different key. Release signing keys are not in this repo. The build does not exercise physical USB or write to a device.

Made by [crabcakes97](https://github.com/crabcakes97).
