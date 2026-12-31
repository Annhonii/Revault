# ReVault

Backup/restore app built into a ROM: Wi-Fi passwords, SMS, call log, contacts, apps + app data.
Target: Android 17. **Not yet built or tested on a device.**

## Install (ROM source root)

```
git clone https://github.com/Annhonii/revault packages/apps/ReVault && bash packages/apps/ReVault/setup.sh
```

`setup.sh` adds one line to the ROM's `vendor/<rom>/config/common.mk` and one to its board sepolicy makefile.
The device tree is not touched. Run it again after a `repo sync` that resets `vendor/`.

## Parts

- `app/` Kotlin UI, platform signed, privileged, `system_ext`
- `daemon/` Rust root helper for private app data (`cargo test` runs on a PC)
- `sepolicy/` runs the daemon in the existing `installd` domain
- `permissions/` privileged and default permission grants

## Not backed up

- Hardware Keystore keys, so banking and some login apps need a fresh login
- `/sdcard/Android/data` and `obb`, MMS, enterprise/WEP Wi-Fi, Bluetooth
- Primary user only
