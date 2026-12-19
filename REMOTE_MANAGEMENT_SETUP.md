# SIS Assistant remote device management – deployment notes

## Firebase project
Uses the existing GPS Camera Firebase project `gps-camera-9af65`, but separate SIS collections:
- `sis_schools/{schoolCode}`
- `sis_devices/{androidId}`
- `sis_config/app`
- `sis_runs/{jobId}`
- `sis_commands/{commandId}`

## Before enabling licensing
1. Firebase Console → Authentication → enable Email/Password and create your own administrator account.
2. Firestore → create database if not already active.
3. Publish the rules below.
4. Host `admin/sis-admin.html` on a private HTTPS host. Do not publish it in an unrestricted public directory.
5. Keep `sis_config/app.licenseRequired` false during pilot. Test pending registration and admin approval on spare tablets. Then enable it.
6. Build and test a release APK. Do not distribute the debug build.

## Firestore rules (starter rules – review before production)
These rules permit an unauthenticated tablet to create its own pending record and update only telemetry fields. Admin writes require a signed-in account; for production, restrict this further to an explicit admin UID allowlist or custom claim.

```javascript
rules_version = '2';
service cloud.firestore {
 match /databases/{database}/documents {
   function admin() { return request.auth != null; }
   match /sis_config/{id} {
     allow read: if true;
     allow write: if admin();
   }
   match /sis_devices/{id} {
     allow get: if true;
     allow list: if admin();
     allow create: if request.resource.data.deviceId == id
       && request.resource.data.allowed == false
       && request.resource.data.status == 'pending';
     allow update: if admin() ||
       (request.resource.data.diff(resource.data).affectedKeys()
         .hasOnly(['lastSeen','model','appVersion']));
     allow delete: if admin();
   }
   match /sis_schools/{id} {
     allow read, write: if admin();
   }
   match /sis_runs/{id} {
     allow read, write: if admin();
   }
   match /sis_commands/{id} {
     allow read, write: if admin();
   }
 }
}
```

## Current implementation scope
- Android app checks `sis_config/app`, creates a pending `sis_devices/{androidId}` record and displays an approval gate.
- Admin web panel can add schools, assign devices, approve and lock devices, and display `sis_runs`.
- Upload-job dispatch and in-app command polling are not yet connected to the SIS automation engine. The dashboard labels this explicitly; do not represent remote uploads as operational until that second integration is implemented and tested.
- Device check is fail-closed when licensing is enabled and the server is unreachable. The sample has no offline grace period.
- Android ID is a practical device identifier, not tamper-proof hardware identity. Use Play Integrity / managed-device enrollment for stronger anti-tamper controls.
- Admin panel currently treats any authenticated Firebase account as admin. Before production, enforce an admin UID/custom claim in rules and in the UI.
- API keys in Android/web clients are identifiers, not secrets. Firestore rules are the security boundary. Never embed service-account credentials in the APK or browser.
