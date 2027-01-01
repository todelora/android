# Todelora cloud on Android (optional)

The app works fully without an account. **Settings → Account & Cloud** is shown only when the build has an API address.

- **Debug builds** use `http://10.0.2.2:8080`, which is the host PC as seen from the emulator. Cleartext is allowed only to 10.0.2.2, 127.0.0.1 and localhost.
- **Release builds** need `-PapiBaseUrl=https://…`.

## What it does

- **Sign-in.** You sign in with a 6-digit code sent by email; there is no password. Tokens are kept in EncryptedSharedPreferences.
- **Plans.** The server's entitlements decide what is allowed. Cloud Sync is free for every registered account (owner decision 2027-01-01); an older server whose Free plan has no sync answers `403 ENTITLEMENT_REQUIRED`, which is handled below. Payment is a placeholder; see heygenda-backend `docs/BILLING_SPEC.md`.
- **Cloud Sync:**
  - **What syncs:** tasks, lists, notes, note folders, note pictures and calendar events, with the same protocol as the Windows app. List groups are not synced on Android.
  - **On by default when signed in (strategy D-047, 2027-01-01; replaces the opt-in of AL1-SPEC-0011 §9.3 MIG-03).** After an email sign-in, at launch and when the app comes to the foreground, `AutoSync` finds the personal space (or creates it, `POST /v1/tenants` with `type: personal`), checks `GET /v1/me/entitlements` and starts sync. Tasks, lists, notes and events made on this phone without an account are merged into the account without a question, after a backup: nothing is replaced or deleted, nothing is sent twice, and the device's never-synced default list hands its tasks over to the cloud default list. The first sync claims Private Spaces. A snackbar says "Cloud Sync is on. N tasks from this phone were synced to your account."
  - **Turning it off.** Settings → Account & Cloud → **Turn off** stops sync on this device (queued changes stay queued) and it stays off until **Turn on Cloud Sync** or a new sign-in. An ended space (`TENANT_NOT_FOUND`) also stays off until turned on.
  - **Signed out:** no Cloud Sync, local only. Logging out keeps everything on the device.
  - **Another account (MIG-09).** If this phone's data was synced with one account and another signs in, nothing is sent or downloaded; Settings says so.
  - **A plan without sync** (older servers): nothing is uploaded, the plan message is shown, and the plan is asked again every 10 minutes in the foreground or at once with **Try again**; sync starts as soon as it is allowed.
  - **Recording.** Once sync is set up, local changes are queued in `sync_outbox`, in the same Room transaction as the change.
  - **Order.** Each sync run pushes first, then pulls. A pull never overwrites unsent edits.
  - **When it runs.** WorkManager runs sync with a network constraint, after local changes, when the app starts, and when the connection comes back.
  - **Adaptive sync (BL-098, backend ADR 0009).** While the app is visible it sends `POST /v1/sync/heartbeat` (at start and resume, then every `heartbeat_interval_seconds`, at most one per 10 s) and follows the server's policy until `expires_at`: one device batches changes until the interval; several devices, or Real-time, upload 2–4 s after a change and open the event stream `GET /v1/sync/events` (`changes` pulls, `policy` sends a heartbeat, `revoked` stops like `TENANT_NOT_FOUND`; reconnects with exponential backoff and jitter and pulls once per connection; a `429` or `404` falls back to the heartbeat's `changes_pending`). Going to the background closes the stream, sends a `background` heartbeat and hands queued changes to WorkManager. The heartbeat's `server_time` corrects local edit times. A server without the heartbeat (404) or with `capabilities.adaptive: false` keeps the schedule above.
  - **Sync timing** (Settings → Account & Cloud, shown when the server has `sync.preferences`): Adaptive (default) or Real-time, and an interval of 5, 15, 30 or 60 minutes, saved with `If-Match`. The background WorkManager period follows the interval (at least 15 minutes). The server's policy is never saved as the preference.
  - **Tasks resolve automatically** when the heartbeat reports `capabilities.auto_resolve`: task mutations carry `conflict_policy: auto`, `edited_at` and `field_edited_at` (per field and per `subtasks/<id>`, `reminders/<id>`, `attachments/<id>`), stamped when the edit is recorded and kept through retries and when later edits join the same outbox entry (`sync_outbox.editsJson`, Room schema 8). Patches carry only the changed fields (collections as whole arrays). The answer is always applied: the server's task replaces the local one, `resolution: deleted` deletes it here, and a `sync_hint` pulls now and syncs every 30 s for 10 minutes. No conflict copy, no prompt. Other kinds keep the version conflicts below.
  - **Conflicts keep both versions.** The cloud version keeps the id, the local version becomes "… (conflict copy)", and the conflict is listed as a sync issue. The copy is sent in the same run.
  - **Note conflicts can be resolved.** The issue remembers the conflict copy (`copyId`, Room schema 4). A banner above the note, or **Compare** in Settings → Sync issues, opens both versions; keep either one, combine both into the note, or keep both. The copy goes to Trash.
  - **Pictures** are uploaded before the note that uses them and downloaded when a note needs them.
  - **Private Spaces (BL-094, backend ADR 0011).** After the pull of each sync, once per launch and account, the app calls `POST /v1/private-spaces/claim` with the synced space's `X-Tenant-ID` (idempotent; no body; the request never names an address). A Space the claim provisions in this space is pulled in the same run. `409 PERSONAL_SPACE_REQUIRED` (an assignment is waiting but this is not the personal space) leaves one sync issue; `403 ENTITLEMENT_REQUIRED` and other refusals are quiet; network and server errors try again at the next sync. The claim never changes the sync status. `space_config` records of `kind: private` are accepted only with an `spp_` + 32 hex id, are never sent as a create, keep the cloud's template, kind and `tagId` in every patch, and are not re-created after the cloud deleted them.
  - **Errors.** A plan that ended (`read_only`) or offline status never deletes local data. `TENANT_NOT_FOUND` turns sync off and keeps the data.
- **Mail Archive** is available in the Windows app only.

## Code

| Part | Where |
| --- | --- |
| Sync engine, wire format, outbox recording, worker | `app/src/main/java/com/alondra1/app/data/sync/` (`SyncEngine`, `WireMapper`, `OutboxRecorder`, `SyncWorker`) |
| Cloud Sync on at sign-in | `data/sync/AutoSync.kt`, `SessionStore.syncOff`, the notice in `navigation/AppNavigation.kt` |
| Adaptive sync | `data/sync/` (`AdaptiveSync` lifecycle and scheduling, `AdaptivePolicy` policy and backoff, `SyncEvents` event stream, `EditStamps` edit times, `SyncPreferences`), `auth/SyncTimingSection.kt` |
| API client, session, account and settings UI | `auth/` (`ApiClient`, `SessionStore`, `AccountRepository`, `CloudAccountSection`) |
| Sync tables | `data/local/SyncEntities.kt`; Room schema 2 adds them (`MIGRATION_1_2`), schema 4 adds `sync_issues.copyId` (`MIGRATION_3_4`) |
| Note conflicts | `domain/NoteMerge.kt`, `NotesRepository.resolveConflict`, `features/notes/NoteConflictScreen.kt` |

## Tests

- `AutoSyncTest` covers the turn-on at sign-in (guest tasks merged once, personal space created, Private Spaces claim, a plan without sync, MIG-09, turning off). `SyncEngineTest` and `WireMapperTest` (JVM, MockWebServer) cover the contract behaviour, including a note conflict that is then combined. Adaptive sync: `AdaptivePolicyTest`, `EditStampsTest` (pure) and `AdaptiveSyncFlowTest` (heartbeat, event stream, auto resolution, older server, preference, against MockWebServer). All features: [FEATURE-MAP.md](FEATURE-MAP.md).
- To check against a real backend, run the devserver (`go run ./cmd/devserver -addr 127.0.0.1:8080 -dir .dev -grant-paid` in heygenda-backend), install the debug build on an emulator, and sign in. The codes are written to `.dev/codes.json` instead of being emailed.
