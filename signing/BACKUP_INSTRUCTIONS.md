# Release Signing Key Backup (CellWatch)

## Why this backup matters

Android only allows in-place app updates (preserving settings, logs, and permissions) when the new APK is signed with the same keystore and has a higher `versionCode`.

If `signalguard-release.jks` or `keystore.properties` is lost:

- Future builds cannot be installed over existing CellWatch installations.
- Users would have to uninstall CellWatch and reconfigure permissions and preferences from scratch.

## Files to back up

Store both files from `signing/` in at least two separate secure locations (for example, an encrypted password manager attachment and an offline USB drive):

1. `signalguard-release.jks` -- PKCS12 / RSA 2048-bit release keystore.
2. `keystore.properties` -- Contains `storeFile`, `storePassword`, `keyAlias`, and `keyPassword`.

## Notes

- Never commit `signalguard-release.jks` or `keystore.properties` to a public repository. Both are excluded in `.gitignore`.
- Expected certificate SHA-256 fingerprint: `193b317e65c4701b7c9fafeb2b7c38037d704a7d97288427e2e8cd8de45a7c63`.
- Enabled APK signature schemes: V1 (JAR), V2, and V3.
- Verify the keystore locally with JDK 21:

```powershell
& "C:\Program Files\Java\jdk-21.0.12\bin\keytool.exe" -list -v -keystore "signing\signalguard-release.jks" -alias signalguard
```

- Always increment `versionCode` and `versionName` in `app/build.gradle.kts` before publishing a new release.
