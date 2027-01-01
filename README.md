# ReVault

Backup/restore app built into a ROM: Wi-Fi passwords, SMS, call log, contacts, apps + app data (including `Android/data` and `obb`).
Target: Android 17. **Not yet built or tested on a device.**

## Install (ROM source root)

```
git clone https://github.com/Annhonii/revault packages/apps/ReVault && bash packages/apps/ReVault/setup.sh
```

`setup.sh` adds one line to the ROM's `vendor/<rom>/config/common.mk` and one to its board sepolicy makefile.
The device tree is not touched. Run it again after a `repo sync` that resets `vendor/`.

## Moving between ROMs

Build the other ROM with ReVault too, then restore from the same folder with the same password.
Restore onto the same or a newer Android version.

## UI and options

Material 3 (Compose) with wallpaper (Monet) colours. Per backup: APK, app data, protected data,
external files, media, safe system settings, Quick Settings tile order and sizes (reboot after restore), history, search, skip cache, gzip compression, one-tap "Backup all", optional passphrase, versions to keep. Granted runtime permissions
are restored automatically. Without a passphrase, Wi-Fi passwords and app data are stored readable.

## Parts

- `app/` Kotlin UI, platform signed, privileged, `system_ext`
- `daemon/` Rust root helper for private app data (`cargo test` runs on a PC)
- `sepolicy/` runs the daemon in the existing `installd` domain
- `permissions/` privileged and default permission grants

## Not backed up

- Hardware Keystore keys, so banking and some login apps need a fresh login
- MMS, enterprise/WEP Wi-Fi, Bluetooth
- Primary user only
