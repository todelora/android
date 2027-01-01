# Changelog

## Unreleased

- **Cloud Sync is on when you sign in** (strategy D-047, 2027-01-01). Signing in with email finds or creates your
  personal space and starts Cloud Sync without a question; tasks made on this phone before signing in are merged into
  your account once, and a short notice says how many. Signed out, the app is local only and logging out keeps your
  data. Settings → Account & Cloud shows the sync status and has **Turn off** (it stays off until you turn it on or
  sign in again). The merge preview and the manual turn-on step are gone. Cloud Sync is shown as free with an account;
  an older server that refuses sync for the plan keeps everything local and is asked again later. Data synced with one
  account is still never sent to another (MIG-09), and Private Spaces are claimed in the first sync.
