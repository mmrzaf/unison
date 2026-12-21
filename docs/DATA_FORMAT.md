# Local data contract

Unison stores one local data format, **v1**. 1.3.0 establishes a fresh v1 baseline for the explicit
local-source model: before opening the database on a device that has not recorded the 1.3.0 baseline,
Unison clears the 1.2.0 database, playlists, and managed audio. Wire protocol remains Protocol 1.

## What v1 consists of

All app-owned data lives in the app's private storage. Linked local documents remain in the user's
chosen document provider and are referenced by persisted SAF grants.

- `databases/unison.db`: the Room database at schema version 1. It holds `tracks`, `track_sources`,
  `playlists`, and `playlist_entries`. Track rows store normalized title/artist/album sort keys and the
  RECENT timestamp, so library paging uses composite SQLite indexes instead of expression sorts.
  `track_sources` has exactly one row per track (`trackId` is unique) with one explicit source:
  - `MANAGED_FILE`: an app-owned content-addressed file with retention policy and optional temporary
    expiry;
  - `LINKED_DOCUMENT`: a local document `uri`, its persisted `grantUri` (the tree root for folder/M3U
    tree documents, otherwise the document URI), document size and modification time, and
    retention/expiry. There is no fallback chain and no copy-on-read.
- `files/tracks/<2 chars>/<SHA-256 track id>`: the content-addressed managed audio store, with its
  staging, resumable partials, and `.delete-pending` markers (see [Architecture](ARCHITECTURE.md#storage)).
  Linked documents do not create files here unless the user explicitly copies one into Unison.
- `files/local-data-baseline`: the 1.3.0 baseline marker used once to clear an older database and
  managed audio before opening Room.
- `files/datastore/unison_settings.preferences_pb`: local peer identity, display name, retention
  policy, and onboarding state. A corrupt file is replaced with defaults (a fresh peer identity) and
  that replacement is recorded in diagnostics.
- `files/diagnostics/`: bounded structured diagnostics (see [Logging](LOGGING.md)).

Active room state is memory-only and never persisted. Persisted URI permissions are reconciled at
startup: grants referenced by active linked tracks are preserved, orphaned operation grants are
released, and linked grants are capped below the platform limit (256 distinct grant roots; a folder or M3U music
folder is one root for all of its documents, a multi-file pick is one root per file).

## Changing it

The exported schema in `app/schemas/` is the reviewed contract, and `scripts/check-data.sh` verifies
its identity hash and query plans. 1.3.0 is the local-data baseline for the 1.3 release line; changes
after 1.3.0 must be deliberately versioned format changes with a migration. Do not silently rename the
database, reset data, add destructive Room fallbacks, or introduce a second local-data namespace.

## Wire protocol

Local data and networking are independent contracts. Unison speaks exactly one strict wire contract,
[Protocol 1](PROTOCOL.md), with no negotiation, fallback decoder, or alternate wire mode.
