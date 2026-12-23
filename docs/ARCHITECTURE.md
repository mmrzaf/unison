# Architecture

## Product model

Unison is a temporary local listening room, not a streaming service or a general file-sync system.
Nearby phones deliberately reach the same verified playable state, then execute one canonical room
playback intent together.

The architecture is optimized for four outcomes:

1. **truthful state** — the UI never pretends a dead room or unavailable song is usable;
2. **deterministic control** — one serialized authority orders queue/playback mutations;
3. **monotonic preparation** — useful file progress converges toward verified READY content;
4. **quiet steady state** — once healthy, the system stops doing unnecessary repair work.

Complexity is accepted when it buys correctness, recovery, responsiveness, security, or measured
transfer efficiency. It is rejected when it creates split ownership or repeated physical work.

## State ownership

`RoomRuntime` is the session composition root. It wires host ports, playback, clock, and room
components together and owns one bounded `SerializedEventLoop<RoomEvent>`. The room actor is the only
writer of canonical room state and of the session state derived from it.

Execution contexts are deliberately few:

- **Room actor** — canonical mutations, playback preparation (media window, readiness, transfer
  demands, retention touches), synchronization decisions, membership, and shutdown. Edges into the
  actor may suspend; effects never run on a second state owner.
- **Playback queue** — player effects only. It receives a snapshot and performs Media3 work; it never
  reads or writes room state.
- **Timers** — session jobs that only wait and then submit an event. They never run room or playback
  work themselves.
- **Published projections** — values that other threads read without a lock: the immutable
  `ClockEstimate` mapping, the `async`-free `RoomStore` flows, and the actor-published sync cadence.

Focused components own decisions that need independent reasoning:

- `RoomReducer` — deterministic canonical queue/member/playback mutations;
- `ControlAdmissionController` — first admission and reconnect authentication;
- `PlaybackSessionCoordinator` — playback revision/reference lifecycle;
- `CanonicalPlaybackCoordinator` — exact local/peer canonical convergence;
- `PeerPlaybackHealthRegistry` — coordinator-side playback/clock readiness leases;
- `RoomMediaReadinessPolicy` — derived `NEEDS_PREPARATION / PREPARING / READY` state;
- `TransferCoordinator` — transfer demand, admission, active routes, and route retry/backoff;
- `TransferCapacityPolicy` — one capacity model shared by coordinator policy and transport guards;
- `TransferManager` — authenticated resumable upload/download execution and verified commit;
- `PlayerExecutor` — the only Media3 mutation authority;
- `PlaybackDirector` — player-facing source resolution, validation and queue refresh; it never writes
  canonical room state;
- `PlaybackSynchronizationRuntime` — local drift/correction policy applied from actor turns;
- `ClockSyncEngine` — actor-owned estimator that publishes an immutable mapping for readers;
- `RoomReconnectPolicy` — bounded coordinator/network/peer recovery windows;
- `PeerNetwork` — host port for peer transport; `ControlHandshake` is the protocol transcript;
- `DiagnosticLog` — one bounded structured observability sink.

The room actor decides when playback preparation, probes and queue refresh run; `PlaybackDirector`
performs player-facing source resolution and validation, then hands one decided timeline to
`PlayerExecutor`. It never reads or writes canonical room state.

The rule is simple: policy owners decide; effect executors execute; effects report typed outcomes back.
No subsystem should reach sideways and manipulate another subsystem's internal lifecycle. A terminal
control message that must be seen (leaving a room) is written before its connection closes, and that
is a transport acknowledgement rather than a sleep.

### Async provenance at the actor boundary

The room actor is also the final validity gate for asynchronous work. A callback-side check is useful
for avoiding unnecessary work, but authoritative mutation happens later and must re-prove ownership
there.

`RoomEvent` ingress is classified by the provenance it requires:

- **actor-local** — ordered local work whose authority is established by actor ingress;
- **device-global** — current process/device observations interpreted against latest room state;
- **session** — work produced for one `SessionJobRegistry` generation;
- **connection** — work tied to one exact control-connection instance;
- **session + connection** — work that requires both proofs.

`RoomSessionProvenance` is the process-local room-id/generation identity used where asynchronous work
must carry both pieces of session ownership. It is not protocol or persisted state. Session-bound
telemetry that intentionally bypasses the canonical actor may use `SessionJobRegistry.runIfCurrent`
for a short non-suspending mutation; generation advancement and that mutation are atomic with respect
to each other.

Cancellation has separate semantics. Genuine cancellation of the room actor owner stops the actor,
but a handler that accidentally throws `CancellationException` while the owner remains active is an
event failure, not permission to terminate the persistent actor.

Inbound control admission captures the room ID and session generation at the final successful
authentication check. `ControlConnected` revalidates that provenance as its first actor operation.
Inbound envelopes carry the actual `ControlConnection` instance that decoded them; the actor compares
that instance by identity with the current peer connection before replay evaluation, liveness refresh,
or protocol dispatch. This deliberately mirrors the existing stale-close identity fence.

## Canonical state vs runtime state

Canonical room history contains shared product truth:

- members;
- queue/order;
- canonical playback intent;
- monotonic queue/playback revisions;
- room options.

Transient runtime facts do **not** belong in canonical history:

- socket state;
- transfer progress;
- source assignment;
- retry timers;
- local file availability;
- preparation progress;
- clock acquisition details.

Those facts are derived locally/coordinator-side and are fenced by session/revision identity.

## Prepare and Play

Preparation and playback are separate operations.

A queue item becomes room-ready only when every listener required for synchronized playback has the
exact verified local content. The local device also requires its own verified file before it may
execute Media3 playback.

- `NEEDS_PREPARATION`: tap means Prepare.
- `PREPARING`: transfer is useful work in progress.
- `READY`: tap means Play/select canonically.

Background prefetch may prepare likely upcoming content automatically, but it never creates hidden
"prepare then replay an old command" state. Canonical playback repair is suppressed while a peer
cannot execute the target media; queue/revision repair remains independent.

## Transfer architecture

Transfer exists only to turn demanded content into verified READY content.

`TransferCoordinator` is the coordinator-side lifecycle owner. It tracks logical demand, admitted
routes, and genuine route backoff inside the serialized room actor.

The shared capacity policy currently allows:

- up to 2 inbound transfers per destination;
- up to 3 outbound transfers per source;
- at most 1 active transfer for a specific source→destination pair;
- at most 1 active route for a track→destination demand.

That permits useful multi-peer concurrency without opening a same-pair socket that can only wait
behind another upload.

Priorities primarily choose **what starts next**. An already admitted useful BODY transfer is not
blindly preempted because speculative playback demand changed.

`TransferManager` executes a granted assignment:

1. route/bind and connect;
2. authenticate the single-use authorization;
3. resume from the verified partial offset;
4. stream bounded authenticated records;
5. verify final SHA-256;
6. atomically commit the managed file;
7. report a typed terminal result.

Transfer-manager callbacks are session-scoped. Progress uses `SessionJobRegistry.runIfCurrent` at the
actual `RoomStore` mutation, while completion/failure events carry the manager generation into the room
actor and are rejected there if the room has advanced. Reconnect status text uses the same atomic
generation fence so an obsolete recovery coroutine cannot repopulate a newer lobby/room UI.

Playback and uploads resolve bytes through one source descriptor: either a managed app-owned file or
a linked local document whose persisted grant, size and modification time still match. There is no
fallback chain and no silent copy-on-read; linked source changes or disappearance are surfaced to the
library UI for re-pick or removal. Share-intent and received tracks are always managed copies.

For managed uploads, `TrackRepository` first resolves the verified content-addressed file (an
unverifiable file drops its source reference instead of being served);
`ManagedFileStore.acquireExistingFileLease` then proves that exact final file still exists and
acquires the upload lease under the per-track commit lock. If deletion wins the handoff gap,
resolution is retried once instead of opening a stale path.

Intentional cancellation is semantically different from network failure and must never penalize a
route or create a retry storm.

## Playback and synchronization

One canonical timeline defines which ready item should play, play/pause intent, and room position.
`PlayerExecutor` serializes every Media3 mutation behind one mutex. Media3 does not independently
author canonical song progression.

A peer may know canonical desired state while being temporarily unable to execute it. In that case it
waits for media or clock recovery rather than repeatedly issuing impossible player mutations.

Natural completion of the final queue item is also canonical state, not a Media3-local special case.
When the coordinator commits the terminal natural pause, `RoomRuntime` records a runtime-only
`TerminalNaturalPause` proof containing the queue item, queue revision, and resulting playback revision.
Only an unchanged matching paused snapshot may convert the next user Play into a canonical
`PlayScheduled(..., positionMs = 0)`. Seeking manually to the end does not create this proof, and any
queue/playback/session revision change invalidates it. The marker is never serialized or sent on the wire.

Media3 boundary attribution is guarded independently. The adapter records physical natural boundaries
with the identity of the item that ended and de-duplicates the END_OF_MEDIA_ITEM / item-transition
callback paths. Android instrumentation exercises the actual pinned Media3 callback behavior; production
attribution logic is changed only when that behavior is reproduced, not from assumed callback ordering.

Output-route identity is similarly conservative. API 33+ uses the audio-attribute-specific active-route
query. API 30-32 cannot reliably answer the same question, so Unison reports `UNKNOWN` instead of
classifying whichever Bluetooth/USB/wired device merely happens to be connected.

System MediaSession capabilities are a contract with external controllers. The service advertises only
operations that `RoomMediaSessionPlayer` can translate into canonical room commands; arbitrary
`COMMAND_SEEK_TO_MEDIA_ITEM` remains unadvertised until arbitrary queue-index navigation has explicit
canonical semantics.

Clock synchronization and drift correction are local. Clock probes are stamped on the connection
reader, before the envelope queues for the room actor, so a busy actor is never measured as network
delay. A playback reference never replaces a scheduled command that already owns the same
transition. Long scheduled waits periodically re-evaluate
the coordinator→local mapping, so clock reacquisition cannot leave a stale sleep target several
seconds in the future.

Healthy steady state should be quiet: occasional clock/reference traffic and useful background
preparation, not constant seek/repair/reassignment churn.

## Room lifecycle

A room is a live network session, not a stale UI object.

```text
CREATING / JOINING
        ↓
      ACTIVE
        ↓
   RECONNECTING
      ↙    ↘
   ACTIVE   ENDED
```

Temporary connectivity loss pauses local synchronized output and gets bounded recovery. Explicit
leave/task exit, coordinator shutdown, hotspot loss that cannot recover, or exhausted coordinator
reconnect ends the session. `ENDED` is terminal.

Unexpected participant loss gets a short reconnect grace. If it does not return, canonical membership
and associated transfer/preparation state are removed. No ghost listener remains indefinitely.

The Unison 1.2+ release lines deliberately do **not** elect a replacement coordinator. Surviving coordinator death
would require a different availability contract and substantially more distributed-state machinery.

## Control and network boundary

Control and file traffic use separate TCP connections. Control traffic has bounded priority classes so
large music movement cannot starve room commands or clock traffic. The release contract is bounded
priority/no-starvation, not a total order between messages that become ready at the same instant; a
dedicated stress test keeps all lower-priority lanes continuously ready while checking guaranteed and
clock service.

Android NSD and LocalOnlyHotspot callbacks are generation-bound. The process-local route authority
preserves the owning Android `Network` where available and binds control/transfer sockets consistently.
Public addresses and DNS joins are rejected.

## Storage

Room database schema 1 stores tracks, one explicit source per track (managed file or linked
document), playlists, and playlist entries only. 1.3.0 is a fresh local-data baseline; the
pre-release 1.2.0 library and managed audio are cleared on upgrade. Active
room state is memory-only.

Managed media is content-addressed by SHA-256. Staging, resumable partials, operation locks,
reason-scoped leases, complete verification, and atomic commit protect imports, playback, cleanup,
and transfer.

Deletion is two-phase when bytes are leased. Removing the final managed reference writes a durable
`.delete-pending` sidecar; the bytes remain readable until the last lease closes, then final/partial
content and the marker are removed under the same per-track lock. `CacheCleanupWorker` resolves markers
after process restart and cancels obsolete markers for track IDs that still have managed database
references.

`REFERENCE_PUBLICATION` is deliberately deletion-protecting but not replacement-protecting. Known-track
repair/registration can therefore hold publication protection without preventing a corrupt target from
being replaced. Imports whose track ID is unknown until hashing use `copyAndHashWithLease` so the
publication lease is acquired inside the final commit lock before the content-addressed path is returned.

## Diagnostics

`DiagnosticLog` is the only application observability sink. Events are structured, bounded, sanitized,
and local-only. Transfer attempts carry operation/assignment correlation IDs so coordinator, source,
and destination lifecycle can be reconstructed without logging authorization secrets.

Release analysis checks both playback and stability invariants; diagnostics are evidence, not another
source of room truth.

## Scale boundaries

- room members: 8;
- room queue: 1,000 items;
- one audio file: 1 GiB;
- M3U: 4 MiB, 10,000 entries, 8,192 characters per line;
- concurrent inbound admissions: 24;
- transfer capacity: shared `TransferCapacityPolicy` values above;
- library presentation: Room/Paging;
- player timeline: bounded moving window around current playable content.
