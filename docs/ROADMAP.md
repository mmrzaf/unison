# Roadmap

This roadmap describes direction, not promises or deadlines. Current candidate evidence belongs in
[`release-evidence/`](release-evidence/README.md); completed implementation work belongs in the
changelog rather than remaining as future roadmap work.

## 1.2.0 stabilization

1.2.0 is the baseline for the 1.2 line. The remaining work is stabilization, not features:

- keep the JVM multi-peer harness as the release gate and extend it with every field report;
- run the API 33 emulator suite locally and the API 30/33/36 matrix through the tag workflow;
- record the accepted limitation that hotspot, real-LAN, VPN, and Bluetooth paths are qualified on
  emulators only.

After 1.2.0, in order of value: qualify the radio paths on physical devices; move the player-facing
flows (rejoin, synchronization, queue refresh) into a playback director so the room actor can become
non-suspending (see ADR-007 for why this is not needed for stability today); then a `:core` JVM
module and a `RoomSession` decomposition.

## 1.3.0

1.3.0 is a fresh local-data baseline. Schema history resets for the explicit-source model: upgrading
from 1.2.0 clears the local library, playlists and managed audio. Wire protocol remains Protocol 1.

- Fix the correctness foundation before feature work: actor and session provenance, atomic media
  source ownership/deletion, storage verification races, network EOF/address/admission lifecycle,
  canonical command bookkeeping, snapshot recovery, synchronization confirmation, retry deadlines,
  probe demand scoping and bounded transfer bookkeeping.
- Move player-facing flows into a playback director and introduce one descriptor-based source
  abstraction for managed files and linked local documents.
- Link local music in place. Local, seekable, persistable documents chosen through Unison's picker,
  folder tree or M3U folder qualify, including temporary/room-only picks. Share-intent and received
  tracks stay managed copies. Each track has exactly one explicit source with no fallback chain and
  no silent copy-on-read; use is verified by size and modification time, changed/missing files offer
  re-pick (same content hash only) or remove, and persisted grants have a hard cap below the platform
  limit.
- Unify import/destination behavior, dedupe by trackId with skipped counts, add recursive folder
  import, and offer All / First N / Random N selection for folder and oversized queue additions.
  Random N selects across the full source and shuffles order with a seeded RNG.
- Finish UI/diagnostics/accessibility polish and physical-device qualification for API 30/33/36
  including router Wi-Fi, LocalOnlyHotspot, VPN and Bluetooth paths.

## After 1.3

- Create the `:core` JVM module and complete the `RoomSession` / `RoomRuntime` decomposition while
  preserving one canonical writer.
- Revisit targetSdk independently from room/playback stabilization.
- Continue Android/OEM compatibility work based on real devices.
- Consider stronger per-peer reconnect identity if the threat model expands to malicious admitted
  participants.

## Explicitly out of scope without a product decision

- Cloud backend or Internet relay
- Accounts or social graph
- Analytics/advertising SDKs
- Streaming-service integrations
- Hidden hosted dependencies
- Protocol negotiation/compatibility layers without a concrete interoperability requirement
