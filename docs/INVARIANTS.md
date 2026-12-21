# Unison invariants

These are stronger than implementation details. A change to room, transfer, playback, storage, or
protocol code should preserve them or explicitly change the product contract.

## Canonical room

1. One serialized room actor is the only writer of canonical room state.
2. Queue and playback revisions never move backward.
3. Stale session/revision/callback results cannot overwrite newer state.
4. `ENDED` is terminal; a new room requires a new session.
5. A disconnected participant either reconnects within bounded grace or leaves canonical membership.

### Async provenance

- Any asynchronous work that may mutate current room state carries enough immutable provenance to
  prove at the authoritative mutation boundary that it still belongs to the current room/session.
- Session-bound results are validated when the room actor consumes them. A producer-side generation
  check may reduce unnecessary work, but is not the correctness boundary.
- Connection-bound work is valid only while the exact connection that produced it remains
  authoritative for that peer. Room/session and connection provenance are separate requirements.
- Device-global observations such as local address/hotspot state intentionally span room generations
  and are interpreted against current state when consumed; they are not historical session results.
- A stale result is discarded as ordinary superseded work. It must not cancel or terminate the
  persistent room actor.
- The actor never suspends on its own bounded inbound event channel; actor-side self-posts use the
  non-suspending path.
- Local commands, transport intents and queued playback effects carry the session generation at
  ingress. Work from an ended generation cannot mutate the lobby or a successor room.
- Connection end-of-stream is a close: the transport notifies the owner and releases pending work
  instead of leaving a silent reader.
- A successfully authenticated inbound control connection may enter canonical state only while the
  exact room ID and session generation captured at final admission are still current.
- A remote envelope may affect replay state, peer liveness, or room state only while the exact
  `ControlConnection` that decoded it remains authoritative for that peer.

## Media readiness and local sources

6. READY means verified media exists for every listener required for synchronized playback.
7. A phone may execute playback only when its own verified source is locally available.
8. Prepare and Play are separate intents: preparing media does not secretly mutate canonical playback.
9. Repeating Prepare for the same queue item is idempotent.
10. Repeated desired state while media is unavailable causes no repeated Media3 mutation storm.

## Local sources

- Every track has exactly one explicit source: a managed app-owned file or a linked local document
  `(uri, grantUri, size, lastModified, persisted grant)`. There is no source fallback chain and no
  silent copy-on-read.
- Only local, non-virtual, seekable, persistable documents chosen through Unison's picker, folder
  tree or M3U folder link. Share-intent and received tracks stay managed copies; ambiguous or
  non-persistable imports fail closed to a managed copy.
- Linked sources are validated by size and modification time before playback or upload. A changed or
  missing linked source is surfaced for re-pick (same content hash only) or remove; validation never
  silently deletes the track or copies another source.
- Persisted grants are tracked by a ledger and hard-capped below the platform limit. Shared tree
  grants are released only when the final linked reference is removed, and temporary linked grants
  are released when the source expires. Startup reconciliation preserves only grants referenced by
  active linked tracks. A document that cannot be linked only because the cap is reached is copied
  and reported as such; the cap never makes a link silently disappear.
- Local data baseline 1.3.0 resets 1.2.0 library, playlist and managed-file state. Source, deletion
  and verification transitions are atomic per track.
- Imports, playlists and queue additions deduplicate by trackId and report skipped counts. Folder and
  oversized queue additions offer All / First N / Random N; Random N selects across the full source
  and shuffles insertion order with a seeded RNG.

## Transfer

11. At most one active route exists for a track→destination demand.
12. All transfer admission uses one shared capacity policy.
13. A source→destination pair never exceeds its configured active-stream capacity.
14. Duplicate assignment/demand must not destroy healthy in-flight work.
15. Useful partial progress is retained across genuine interruption and resumes from the stored offset.
16. Intentional cancellation is never classified as route/network failure.
17. One genuine failure produces one bounded retry decision; retry timers do not multiply.
18. A file becomes complete/READY only after final SHA-256 verification and atomic commit.
19. Transfer progress, completion, and failure may affect current room state only while they belong to
    the active session generation at the actual mutation boundary.
20. An upload streams only from a resolved source descriptor: a linked document whose size
    and modification time still match, or a managed file whose verified readability was resolved
    first and whose exact final path was leased atomically against deletion.
21. Logical managed-file deletion either removes bytes immediately or creates a durable pending-delete
    obligation that completes when the final lease is released.
22. Publication of a legitimate managed reference blocks deletion without blocking corruption repair or
    verified replacement. Successful publication reconciles any pending deletion while that publication
    lease is held; a later logical delete creates a new deletion obligation.
23. Per-track reference publication and deletion decisions are serialized; a stale deletion
    obligation cannot remove bytes published by a later logical reference. Corrupt-file cleanup
    deletes only the exact failing snapshot and never a freshly repaired replacement.

## Playback and synchronization

24. `PlayerExecutor` is the only Media3 mutation authority; the playback director owns player-facing
    source resolution and queue refresh without writing canonical room state.
25. Wrong item/play-state/revision is repaired before position drift.
26. Unexecutable canonical media is waited on, not repeatedly forced into Media3.
27. Long scheduled commands re-evaluate changing clock mapping before execution.
28. Once room and player state are correct, reconciliation becomes quiet.
29. Transfer load must not become the owner of control/playback timing.
30. A final item that paused because of a genuine natural terminal boundary has one canonical replay
    meaning: a subsequent Play restarts that item at position 0. A manual seek to the media duration is
    not equivalent to a terminal natural boundary.
31. One physical natural media boundary is attributed to the item that actually ended and produces at
    most one boundary revision, independent of Media3 callback ordering.
32. On Android API 30-32, inability to query the actual active media route is represented as `UNKNOWN`;
    connected-device inventory is never promoted into a confident active route.
33. MediaSession advertises only commands that Unison can translate faithfully into canonical room
    behavior.

## Lifecycle and resources

34. Explicit app/task leave ends that phone's room session and synchronized playback.
35. Unrecoverable coordinator/network loss ends the room truthfully; no zombie room remains.
36. Leaving/ending releases transfer work, sockets, scheduled commands, locks, hotspot ownership, and
    session jobs.
37. Queues, retries, diagnostics, sockets, and jobs remain bounded.

## Security and privacy

38. Protocol 1 is strict: no negotiation/fallback decoder or unknown-field compatibility path.
39. First admission, reconnect, and file transfer are authenticated for their explicit purpose.
40. Received content is never trusted by filename/metadata; SHA-256 identity is authoritative.
41. Diagnostics never persist raw room secrets, PINs, authorization tokens/proofs, content URIs, or
    private application paths.
42. Unison remains local-only: no hosted runtime, analytics, account, advertising, or cloud relay.
43. A participant endpoint may advertise a transfer port, but its canonical host address is derived
    from the authenticated control socket; an admitted peer cannot redirect transfers to another LAN host.
44. Under sustained lower-priority control traffic, guaranteed canonical messages and clock traffic are
    not starved. Priority is a bounded-latency/no-starvation contract; simultaneous-ready messages do not
    require a mathematically total arrival order.
45. The room-code SRP arithmetic remains covered by a published SRP-6a conformance vector. JVM
    modular exponentiation is not claimed to be constant-time; that residual limitation is explicit in the
    1.2 security review and must not be "fixed" with unaudited custom cryptography.

## Transport

46. A terminal control message (leaving a room) is written to the transport before its connection is
    closed; no sleep or retry window substitutes for that acknowledgement.

## Engineering rule

A subsystem may be sophisticated, but it must own the information required to make its decision.
State changes should trigger reconciliation; reconciliation should produce a physical effect only when
that effect differs from what is already correct or underway.
