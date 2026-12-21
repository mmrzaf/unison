# ADR-008: Linked local sources and the 1.3.0 baseline

**Status:** Accepted for 1.3.0

## Context

1.2.0 copies every imported file into the app-owned content-addressed store, including files chosen
locally through Unison's picker. An earlier source model allowed managed and URI sources to coexist
with a fallback chain and copied URI sources on read, which made ownership, deletion and playback
unverifiable. The 1.3.0 line is a fresh local-data baseline; 1.2.0 schema history is not carried
forward.

## Decision

- Every track has exactly **one explicit source**: either a managed file or a linked local document
  `(uri, size, lastModified, persisted grant)`. There is no source fallback chain and no silent
  copy-on-read.
- Local, seekable, persistable documents chosen through Unison's picker, folder tree or M3U folder
  link automatically, including temporary/room-only picks (their grant is released when the source
  expires). Share-intent imports and received tracks always stay managed copies. Cloud or virtual
  documents are copied.
- Linked sources are validated by size and modification time before playback or upload. A changed or
  missing source is surfaced with re-pick (same content hash only) or remove. Persisted grants are
  tracked by a ledger with a hard cap of 256 grants, half the 512 Android 11+ keeps before it silently
  evicts the oldest. A folder or M3U music folder is one grant for all of its documents; a
  multi-file pick is one grant per file. Documents that exceed the cap are copied and the import
  result says so, because the platform offers no way to link them.
- Player and transfer paths resolve bytes through one descriptor-based source abstraction, not a
  raw `File` assumption. The playback director owns player-facing resolution and lifecycle.
- 1.3.0 resets local data to a fresh schema baseline. An upgrade from 1.2.0 clears the local library,
  playlists and managed audio. Wire protocol remains Protocol 1.
- Import destinations are unified, duplicate track ids are skipped and reported, and large/folder
  queue additions offer All / First N / Random N selection. Random N selects across the whole source
  and shuffles order with a seeded RNG.

## Consequences

- An import reports what it did (linked, copied, copied because of the grant limit, skipped), taken
  from the per-document outcome and never inferred from database state afterwards.

- All import paths must know whether they create a managed copy or a linked source; an ambiguous
  path fails closed to a managed copy.
- Persisted grant reconciliation at startup must preserve active linked tracks and release only
  orphaned grants.
- Source state, deletion and verification transitions are atomic per track; they are a prerequisite
  for linked sources.
