# 32. The sync protocol: write-once raw data, last-write-wins metadata, purging tombstones

Date: 2026-12-24

## Status

Accepted. Supersedes the tombstone part of ADR 0028 on the server: a deleted activity's raw data
is no longer kept.

## Context

M3.3 connects the phone to the server. The phone's database is the source of truth and works with
no network (CLAUDE.md, local-first). The server's copy must be a complete backup: raw points and
sensor samples, not a derivative. Two-way sync is wanted: a second device, or a reinstalled phone,
gets every activity back with its raw data.

An activity has two parts that behave differently. Its raw data never changes once recorded. Its
metadata (name, notes, type, visibility) is edited, possibly on two devices. The plan asks for
last-write-wins on metadata and says not to build CRDTs.

On the phone, deleting an activity deletes its raw points (ADR 0012). The server's V1 tombstone
(`activities.deleted_at`, ADR 0028) kept them until the account was deleted. That held
coordinates the user believed were erased.

## Decision

### Wire format

The DTOs live in `:core` (`io.github.martinzitka.trailog.core.sync`), so the phone and the server
cannot disagree about them. `kotlinx-serialization-json` becomes a `:core` dependency for this.
`SyncJson` is the one configuration: unknown keys are ignored, so either side may add fields;
absent optional values are omitted; non-finite numbers are not JSON and are refused. Instants are
ISO-8601 UTC strings. Units are SI with no suffixes. Enumerations (activity type, sensor type,
visibility) travel as strings, so a client meeting a value from a newer build can still decode
the rest of a page. `SyncValidation` turns DTOs into domain values and names the first bad field.

### Endpoints

All under `/api/v1`, all behind the access token, all scoped to the caller. Another user's
activity answers exactly as an id nobody holds.

| Request | Body | Answers |
|---|---|---|
| `PUT /activities/{id}` | `ActivityUploadDto` (metadata, points, samples) | 201 created · 200 already stored with the same hash (metadata merged LWW) · 409 stored with a different hash · 410 the user deleted it · 400 · 413 · 415 |
| `GET /activities/{id}` | — | 200 `ActivityDownloadDto` · 404 · 410 |
| `PATCH /activities/{id}` | `ActivityMetadataDto` | 200 `ActivityStateDto`, the winning metadata either way · 404 · 410 · 400 |
| `DELETE /activities/{id}?deletedAt=<ISO-8601>` | — | 204, always, also for an id never uploaded |
| `GET /sync/changes?since=<cursor>&limit=<n>` | — | 200 `SyncChangesDto` · 400 bad cursor or limit |

`PUT` and `PATCH` answer with `ActivityStateDto`: id, seq, contentHash, startTime, endTime and
metadata. Errors are `SyncErrorDto`: a stable code (`invalid_field`, `malformed_body`,
`payload_too_large`, `unsupported_encoding`, `not_found`, `gone`, `content_conflict`,
`invalid_cursor`) and, for validation errors, the field path such as `points[12].latitude`. An
error never quotes a value, and a decoder's own message, which quotes the input around the
failure, is discarded unread.

`deletedAt` is the deleting device's time. Without it the server's clock is used.

### Content hash; raw data is write-once

`ContentHash` is a SHA-256 over a canonical byte encoding of the raw points and sensor samples,
in the order given, and nothing else. Its KDoc defines the encoding exactly: fixed field order,
doubles as raw IEEE bits, a presence byte for each nullable, time as epoch microseconds. The output
is `v1:` and 64 hex digits; the prefix lets a later encoding coexist with stored v1 hashes. A test
pins a golden value computed independently of the implementation.

Times are hashed truncated to the microsecond, because PostgreSQL `timestamptz` keeps no more. The
server truncates every instant the same way before storing it, so its stored copy hashes exactly
as the upload did. Android fixes carry milliseconds, so nothing real is lost.

The server computes the hash itself. Raw data is never replaced: an upload with the stored hash is
the same upload and succeeds (200), one with a different hash is refused (409) and changes nothing,
metadata included. A changed recording is a different activity with a different id.

The whole upload is one transaction. An interrupted upload leaves nothing, and a retry is safe.

### Metadata is last-write-wins

`updatedAt` in the metadata is the editing device's clock at the moment of the edit. The server
applies incoming metadata only if its `updatedAt` is strictly later than the stored one; on a tie
the stored value stays, so every device converges on the same answer. `PATCH` and a repeated `PUT`
both merge this way and both return the winning state. A changed type recomputes the cached
statistics and the geometry, which depend on it.

Client clocks can be wrong. A device with a clock far in the future wins every edit until real
time catches up. That is accepted: metadata is a name and some notes, and the plan rules out
anything heavier.

### Deletes purge, and leave a tombstone

`DELETE` removes the activity row, which cascades to raw points, sensor samples and statistics,
and the geometry goes with the row. It writes a row in `activity_tombstones` (user, id, deletedAt,
seq) in the same transaction. That is all that remains: no coordinate and no metadata. This matches
the phone (ADR 0012) and replaces ADR 0028's `deleted_at` column, which V5 drops after moving any
existing tombstone over and purging its data.

The tombstone makes the delete propagate through the changes feed, and makes a later `PUT` of the
same id a 410, so a device that missed the delete cannot resurrect the activity. Deleting an id the
user never uploaded creates a tombstone too, for the same reason. A second delete keeps the first
tombstone, its time and its seq.

Tombstones live as long as the account. They are an id and a time each; a pruning policy can come
if that ever matters.

### The changes feed

A global sequence `sync_seq` numbers every change. An activity takes a new `seq` when it is
created and when its metadata changes; a tombstone takes one when it is created. The feed returns
the caller's activity headers and tombstones with `seq` greater than the cursor, in `seq` order, at
most `limit` (default and maximum 500, larger values are clamped). A header carries metadata,
contentHash, startTime and endTime; a tombstone carries `deleted: true` and `deletedAt`. The
response has `nextCursor`, to send as the next `since`, and `hasMore`.

The cursor is the last seq seen, in decimal, but it is opaque by contract: clients store it and
send it back. Anything that is not a non-negative 64-bit decimal is a 400.

**A reader must never skip a row that commits late.** Sequence values are drawn at write time, and
transactions can commit out of order, so a reader could see seq 11 while seq 10 is still
uncommitted, advance past it, and never see it. Every write to a user's activities therefore takes
a per-user transaction-scoped advisory lock *before* drawing a sequence value. Within one user,
seq order is then commit order, and a feed that shows seq *n* already shows everything of that user
below *n*. Values of different users interleave, which does not matter because nothing compares
them. The lock also makes concurrent identical uploads harmless: the second waits, then finds the
first and answers 200.

### Request size and compression

`PUT` accepts `Content-Encoding: gzip`; any encoding other than gzip or identity is a 415. A JSON
track compresses several times over, which matters on a phone's uplink.

Its body is limited to **64 MiB**, both as sent and after decompression, so a small gzip body
cannot inflate without bound. A fix is about 300 bytes of JSON with every field present, so the
limit holds some 200,000 fixes: over two days at 1 Hz, against a longest plausible single activity
of about a day. The body is parsed whole, so the limit is also what one request can claim in
memory. A declared `Content-Length` over the limit is refused before reading. `PATCH` bodies are
limited to 1 MiB. Over the limit is a 413.

### Rows from before V5

`activities.content_hash` is nullable only for rows stored before V5. SQL cannot compute the hash,
and no deployment holds such rows, but a placeholder value would silently be wrong. The repository
fills a missing hash from the stored points the first time it needs one, without bumping seq,
because the data did not change. Every row written since V5 has one.

### How the client is expected to use it

A later change builds this on the phone. The intended loop:

1. **Push finished activities.** `PUT` each finished activity the server has not acknowledged.
   201 and 200 both mean stored; record the returned seq and hash. 409 means the server holds
   different raw data under this id, which a correct client never causes: surface it, do not
   retry. 410 means another device deleted it: apply the delete locally. Unfinished recordings
   never sync.
2. **Push metadata edits** with `PATCH`, stamped with the time of the edit. Apply the returned
   state: it is the winner, which may be another device's edit.
3. **Push deletes** with `DELETE` and the time of the delete. Keep a local tombstone until the
   server acknowledges with 204.
4. **Pull changes.** Page through `/sync/changes` from the stored cursor until `hasMore` is false,
   then store `nextCursor`. For a tombstone, delete locally, raw points included (ADR 0012). For a
   header whose id is not on the phone, download it with `GET` and store it. For a known id, apply
   the metadata if its `updatedAt` is later than the local one.

Every step is idempotent, so an interrupted sync simply runs again.

## Consequences

- A synced activity can be rebuilt on any device from the server alone, raw data included.
- A delete on any device erases the coordinates everywhere they were synced. An activity the user
  wants to keep must be exported before it is deleted, as on the phone already.
- Raw data on the server can never be silently replaced by a buggy or compromised client: it can
  only be deleted.
- Per-user writes are serialised. One user's upload makes that user's other writes wait for a few
  seconds at most; other users are unaffected.
- Changing the hash encoding means a `v2:` prefix and a decision about stored v1 hashes. Changing
  anything about it silently would make every stored activity look like a conflict.
