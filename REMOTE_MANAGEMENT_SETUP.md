# SIS Assistant – remote management: setup, deployment, tests

Firebase project `gps-camera-9af65`. Collections: `sis_admins`, `sis_schools`, `sis_devices`,
`sis_device_status`, `sis_config`, `sis_commands`, `sis_runs`, `sis_audit`.

## What was built
- **Android** (`RemoteAgent.kt`, `DeviceLicense.kt`, small hooks in `Runner/HelperService/MainActivity/Store`):
  anonymous Firebase Auth identity, device record bound to that UID, command listener, claim-once
  transaction, validation, job tracking, heartbeat, restart recovery.
- **Dashboard** (`docs/admin/sis-admin.html`): overview, devices, remote control (STATUS / SYNC / DRY RUN /
  START / STOP), live jobs, history, audit log, schools and licensing. Live Firestore listeners.
- **Rules** (`firestore.rules`): admin allow-list, UID-bound devices, command lifecycle and parameter
  validation, append-only audit log.
- **Privacy**: Firebase receives only counts, CSV row positions and anonymous outcome codes. No names,
  roll numbers, Form-B, CNIC or marks.

## Deployment order (important: follow it)
1. **Firebase Console → Authentication → Sign-in method**: enable **Anonymous** (tablets) and keep
   Email/Password (admins).
2. **Create your admin record**: sign in once on the dashboard (it will say "Not authorized" and show your
   UID), then in Firestore create `sis_admins/<your-uid>` with `active: true` (boolean). Only the Console can
   write this collection.
3. **GitHub secrets** (Settings → Secrets → Actions): keep `GOOGLE_SERVICES_JSON`; add
   `SIS_KEYSTORE_PASSWORD` and `SIS_KEY_PASSWORD` (the values previously hardcoded in `app/build.gradle.kts`),
   optionally `SIS_KEY_ALIAS` (default `sishelper`) and `SIS_KEYSTORE_BASE64`
   (`base64 -w0 app/sishelper.jks`). The signing identity does not change. Without the two password secrets
   the build fails with a clear message.
4. Push; download the APK artifact; **install it on every tablet before step 5** (old APKs use unauthenticated
   REST and will be locked out by the new rules).
5. Deploy rules: `firebase deploy --only firestore:rules` (uses `firebase.json`, `.firebaserc`).
6. Publish `docs/` (GitHub Pages) behind HTTPS; the page is `docs/admin/sis-admin.html`.
7. **Re-bind existing tablets**: an already-registered tablet has no `ownerUid`. Open the app once; it asks
   for binding. In *Devices*, press **Bind**, then **Approve**. (Re-binding always resets approval.)
8. Assign each device to a school; on the tablet import the CSV, enable Accessibility.
9. For live uploads the tablet owner must switch on **Remote live uploads** in the app (default OFF).
   Dry Run never needs it.

## Command model
`queued → accepted → running → completed | failed | stopped`, plus `rejected`, `expired`.
- Created only by an admin; the rules check device approved/unlocked/bound, school assigned and active,
  scope/term consistency, and require an audit record in the same batch.
- Tablet claims with a transaction (`queued→accepted`); any other state is skipped, so a listener
  reconnect cannot run a command twice. Rules refuse acceptance after `expiresAt` (server clock):
  START/DRY RUN live 3 min, others 10 min. A START/DRY RUN already waiting when the app (re)attaches is
  rejected, never run after a restart.
- START requires `liveConfirmed` (typed phrase in the dashboard); Overwrite also requires `overwriteConfirmed`.
- One job per tablet. STOP is cooperative (checked between steps); if the runner is still busy after 20 s the
  STOP command is reported `failed`. A stopped job is `stopped`, never `completed`.
- Remote runs with Overwrite OFF also make **Monthly Test** refuse to change existing marks (the local panel
  keeps its original behaviour).

## Test checklist (NOT yet executed – run on spare tablets / test data first)
| # | Test | Expected |
|---|------|----------|
| 1 | Admin login | Active admin sees dashboard; non-admin sees "Not authorized" |
| 2 | School registration | School appears, audit `SCHOOL_CREATE` |
| 3 | Device registration | New tablet appears pending, bound |
| 4–6 | Approve / Lock / Unlock | State changes; running job stops on lock |
| 7–8 | STATUS / SYNC | Command completed, heartbeat updates |
| 9–12 | DRY RUN Monthly, SBA 1, 2, Final | Nothing saved in SIS; counts correct; run `completed` |
| 13 | START first 5 | Exactly 5 processed |
| 14 | STOP during run | Run and command `stopped` |
| 15 | Retry failed | Only failed students |
| 16 | Duplicate command | Second instance skipped |
| 17 | Wrong school | `rejected` (and rules refuse mismatched creation) |
| 18 | Missing CSV | `rejected` |
| 19 | SBA without term | UI blocks; rules refuse |
| 20 | Offline device | Buttons disabled; queued command expires |
| 21 | Kill app mid-run | Run `interrupted`, command `failed` after restart |
| 22–23 | Unauthorized admin / device | Permission denied |
| 24 | Rules | Run the Firebase Emulator rules unit tests for the above |

## Known limitations
- Verified here only: dashboard JavaScript (syntax + headless-browser run with a mocked Firebase SDK) and
  field-name consistency between Android, dashboard and rules. **Not verified:** Kotlin compilation, the
  Gradle/GitHub build, Firestore rules in the emulator, any run on a real tablet or the SIS app.
- The tablet cannot tell which school the logged-in SIS session belongs to, nor which term a CSV holds.
  Mitigations: school/term in every command, typed confirmation, Dry Run first.
- A school deactivated after a command was issued is re-checked only at issue time (tablets cannot read
  `sis_schools`); commands live at most 10 minutes.
- Audit entries for device approve/lock are written client-side in the same batch but not rule-enforced
  (command audits are). Tamper-proof auditing needs Cloud Functions (Blaze plan).
- Anonymous UID changes on reinstall/clear-data: the admin must Bind again. Anyone who knows a tablet's
  Android ID can request binding, but cannot approve.
- Online status uses the admin browser's clock against the server heartbeat (±minutes is fine).
- The signing keystore and its password are already in git history; rotating them would change the app's
  signing identity, so they were not rotated.
- Dry Run navigation uses the existing guarded Back/discard logic; the existing generic dialog fallback in
  `dismissDialog()` was left unchanged.
