# 34. The app's sync engine: bookkeeping tables, one run in five steps, WorkManager

Date: 2026-12-24

## Status

Accepted. Clarifies ADR 0012's deletion rule.

## Context

ADR 0032 defines the sync protocol and the server side; ADR 0033 signs the app in. This is the
phone's half: deciding what to send, applying what comes back, and doing it in the background
without ever endangering a recording or the raw data.

Fixed by the user beforehand:

- Two-way, full data. The phone uploads its finished activities (raw points, sensor samples,
  metadata) and downloads any server activity it lacks, raw data included, computing statistics
  itself. Metadata flows both ways by last-write-wins on `updatedAt`; the server keeps ties.
- Raw data is write-once on the server. A 409 means a client bug: it is shown to the user and never
  "resolved" by overwriting either side.
- Deletes purge everywhere and propagate by tombstones.
- Unfinished recordings never sync.

## Decision

### Schema (Room version 6, migration 5 → 6, purely additive)

- **`sync_tombstones`** (`activityId`, `deletedAt`, `pushed`): a delete made on this phone that the
  server must hear about. `ActivityRepository.delete` writes it **in the same transaction** as the
  delete, whether or not anyone is signed in, so a delete can never be forgotten. Rows stay after
  they are acknowledged (an id and a time each), so a switch to another server can send them again.
- **`activity_sync`**, one row per activity: `status` (`SYNCED`, `CONFLICT`, `FAILED`, `DOWNLOAD`),
  `contentHash` (the hash the server is known to hold *and* that matches the phone's raw data; null
  until established), `serverSeq`, `syncedUpdatedAt` (the metadata version the server is known to
  hold), `errorCode` (a short code such as `content_conflict`, `hash_mismatch`, `invalid_field`),
  `changedAt`. No row means "never synced", which is why the migration backfills nothing: every
  activity recorded before sync existed is, truthfully, not on a server yet.
  There is **no foreign key** to `activities`, because a `DOWNLOAD` row describes an activity the
  phone does not hold yet; every delete path removes the row explicitly.
- **`sync_meta`**, a single row: the `server` URL and `accountId` the rest of the state belongs to,
  the feed `cursor`, and `lastSuccessAt`, `lastAttemptAt`, `lastError` for the status screen.

None of the three holds a coordinate, a name or a note. All of it is disposable bookkeeping:
dropping it loses no data, it only makes the next sync re-check everything.

### Identity: the state belongs to one server and one account

Markers saying "the server has this" are only true for the server that said so. At the start of
every run the engine binds the state to the signed-in identity (`server`, account id from `/me`);
if it was bound to anything else, every `activity_sync` row and the cursor are dropped and every
tombstone is marked unsent. Signing out unbinds the same way. Local activities are never touched —
they are simply uploaded to the new server, which is the local-first promise working as intended.

Every bookkeeping write runs in a transaction that first checks the bound identity is still the
one the run started with. A sign-out or account switch landing mid-run therefore cannot be
overwritten by the run's late results: the write is refused and the run stops.

### One run

`SyncEngine.sync()` (plain Kotlin over Room, `SyncApi` and the session; no Android types in its
logic) does, in order:

1. **Deletes.** `DELETE /activities/{id}?deletedAt=` for each unsent tombstone; 204 marks it sent.
2. **Uploads.** Each finished activity without an acknowledged hash: metadata plus raw points and
   samples **in stored (insertion) order**, JSON, gzip-compressed once before the call so the retry
   after a token refresh sends identical bytes. Stored order rather than time order because the
   content hash covers the order given and raw order is data; insertion order is the only stable
   one (ties in `time` have no SQL order). 201/200: the server's `contentHash` must equal the
   locally computed one, else `CONFLICT`/`hash_mismatch`; on a match the row becomes `SYNCED` and
   the returned metadata is merged. 409: `CONFLICT`/`content_conflict`. 410: deleted on another
   device, so it is deleted here (see below). Other 4xx: `FAILED` with the server's code, retried
   next run.
3. **Metadata.** Each synced activity whose local `updatedAt` is later than `syncedUpdatedAt` is
   `PATCH`ed and the returned winner applied. 404 (the server lost it, e.g. restored from an older
   backup) drops the row so the next run uploads it again; 410 deletes here.
4. **Pull.** `GET /sync/changes` from the stored cursor, page by page until `hasMore` is false. The
   cursor is saved after each page's entries are applied (each entry in its own short transaction),
   so an interrupted pull resumes at the first unapplied page, and re-applying an entry is
   harmless. A tombstone deletes the activity here. A header for an id the phone lacks queues a
   `DOWNLOAD` row, unless the phone has a tombstone for it. A header for an id it has compares the
   hash (the row's acknowledged hash, or one computed from the stored points) — a difference is
   `CONFLICT`/`feed_conflict` — and merges metadata.
5. **Downloads.** Each `DOWNLOAD` row is fetched, validated with `SyncValidation`, and checked
   against its own `contentHash` before anything is stored. Then the activity, its points and
   samples in the server's order, and statistics computed here go in one transaction. A download
   that fails validation stays queued with `invalid_response` (a newer app may read it); 404/410
   drop the row.

**Last-write-wins** is evaluated in milliseconds (the phone's resolution): the server's metadata is
applied when its `updatedAt` is later than or equal to the local one — equal is the tie the server
keeps — and the local value stays when it is newer, to be sent in step 3. Applied metadata keeps its
own `updatedAt`. A local edit is stamped with `max(now, stored updatedAt + 1 ms)`, so an edit made
after applying one from a device whose clock runs ahead is still newer, rather than silently losing.

**Visibility** is not stored on the phone: `private` is the only value that exists (ADR 0032), so
the phone always sends it. When sharing adds values (M5.3) it becomes a column.

**Conflicts are sticky.** A `CONFLICT` row is never retried, never cleared by a later run, and
neither copy is changed. It is listed on the status screen. Clearing one is deliberately left to a
future explicit user action; a correct client never produces one.

**Failure scope.** An answer about one activity (4xx other than 401/408/429) marks that activity and
the run goes on. A failure that would hit every request — no network, an untrusted certificate, a
non-Trailog answer, no session (401 after the refresh), 408/429, 5xx — stops the run at once with a
code in `sync_meta.lastError`; everything written until then is consistent, and the next run
continues. An invalid cursor (the server was rebuilt) clears the cursor and stops; the next run
reads the feed from the start.

**Unfinished recordings never sync.** Any activity with a `recording_sessions` row — recording,
paused, stopping or interrupted — is excluded from every worklist and from deletes arriving from the
server.

**Recording is never blocked.** Sync writes in short transactions, one per activity or feed entry;
uploads read the points outside any transaction. Recording writes a fix a second and at worst waits
for one activity's insert.

### `recordedAt` of a downloaded point

The time of the download. The column means "when this row was written on this phone" (ingest lag),
and that is the truth for a download. It is not part of the wire format or the hash.

### Downloaded times

The phone stores epoch milliseconds. A fix from another Android phone has nothing finer. Should the
server ever hold a sub-millisecond time (a future importer), the local copy is truncated, its locally
computed hash would differ, and the phone keeps the server's announced hash as the acknowledged one:
the download is verified against the server's hash *before* truncation, and a downloaded activity is
never uploaded back, so no false conflict arises.

### Deletes arriving from the server (amends ADR 0012)

ADR 0012 allows raw points to be deleted only by an explicit, confirmed user delete. A tombstone in
the changes feed, or a 410 answering an upload, **is** such a delete — made by the user on another
device. Applying it here is therefore allowed. It goes through
`ActivityRepository.deleteDeletedElsewhere`, which removes exactly what a local delete removes, raw
points included, writes no new tombstone (the server has one), and refuses an activity with a
recording session row. No other automatic path may delete raw points.

### Scheduling (WorkManager 2.10, `androidx.work:work-runtime-ktx`)

- **On demand:** unique one-time work `trailog-sync`, `APPEND_OR_REPLACE`, so a change made while a
  run is going gets its own run after it. Requested after an activity is finalised (including
  automatic finalisation by recovery), edited, deleted or imported, and after sign-in. Not
  expedited: expedited work needs a foreground notification on Android 11 and older, and nothing is
  urgent — the phone already holds everything.
- **Periodic:** unique periodic work `trailog-sync-periodic`, every **6 hours**, `KEEP`, scheduled
  while signed in and cancelled on sign-out. Local changes do not wait for it; it only bounds how
  late a change made on *another* device appears here, and retries what failed. A run with nothing
  to do is one small request.
- Both require a connected network and back off exponentially from 30 s when a run stops for a
  reason that may pass (network, 408/429/5xx).
- WorkManager initialises through its default startup provider; nothing in app startup changed. A
  JVM test that touches code requesting a sync, without WorkManager set up, gets a no-op.

`SyncController` is the process-wide wiring (engine, overview flow, schedule kept in step with the
account state). The worker and the Server account screen are its only users; recording, history,
export and import still never read the account.

### Status UI

A "Sync" card on the Server account screen while signed in: last successful sync (through the one
formatter), activities waiting to upload, activities that failed and will be retried, why the last
run stopped, a "Sync now" button, and the list of activities in conflict with what that means. No
indicator on the activity detail screen yet.

### Logging

One line per run, counts and a stop code only, tag `TrailogSync`. A test captures the log and
asserts no coordinate-shaped number appears.

## Consequences

- A phone that signs in uploads its whole history once; after that only changes move.
- Switching account or server re-uploads everything to the new one and sends it every local delete
  ever made — the phone is the source of truth.
- A conflict stays until a later change adds a way to resolve it explicitly. A correct client never
  produces one; if one appears it is a bug report, and both copies are intact for diagnosing it.
- Background sync and the real-server round trip are untested on a device: the engine is tested
  against an in-memory server through the real HTTP client, but WorkManager scheduling, Doze, OEM
  battery management and a real TLS server need a device and the developer's server.
- New dependency: `androidx.work:work-runtime-ktx` 2.10.1 (Apache 2.0, AOSP), and `work-testing` for
  tests. 2.10 is the newest line still on Room 2.6, which the app uses.
