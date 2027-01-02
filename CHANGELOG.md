# Changelog

## Unreleased

- **Free plan limits** (backend PLAN-LIM-01, D-048 with D-034, 2027-01-02). Settings → Account & Cloud on the Free plan
  shows how many tasks are in the cloud of the 10,000 included and how much of the 50 MB of cloud storage is used, as
  two meters TalkBack reads with their values (paid plans show none; the server's `limits` are null there). A change
  the cloud refuses at a limit (`422 LIMIT_REACHED`, `507 STORAGE_QUOTA_EXCEEDED`) stays on this device, is listed once
  under Sync issues with the server's message, and is not sent again at every sync: it goes up again when the plan
  changes or usage goes down (something was deleted). A note picture or task file without room stays here too, and the
  sync no longer reports a 507 as "The cloud is busy" and retries it. `error.limit` tells the plan limit from a
  technical cap; only the plan limit says that deleting items frees room. Room schema 10 (`sync_held`).

- **Cloud Sync is on when you sign in** (strategy D-047, 2027-01-01). Signing in with email finds or creates your
  personal space and starts Cloud Sync without a question; tasks made on this phone before signing in are merged into
  your account once, and a short notice says how many. Signed out, the app is local only and logging out keeps your
  data. Settings → Account & Cloud shows the sync status and has **Turn off** (it stays off until you turn it on or
  sign in again). The merge preview and the manual turn-on step are gone. Cloud Sync is shown as free with an account;
  an older server that refuses sync for the plan keeps everything local and is asked again later. Data synced with one
  account is still never sent to another (MIG-09), and Private Spaces are claimed in the first sync.
