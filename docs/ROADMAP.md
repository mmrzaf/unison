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

After 1.2.0, in order of value: qualify the radio paths on physical devices; the 1.3.0 line adds the
playback director and descriptor-based source abstraction; the next structural step is the `:core`
JVM module and `RoomSession` decomposition (see ADR-007 and ADR-008).

## 1.3.0 stabilization

1.3.0 is a fresh local-data baseline for the explicit-source model (see
[ADR-008](decisions/ADR-008-linked-local-sources.md)). Upgrading from 1.2.0 clears the local library,
playlists and managed audio; wire protocol remains Protocol 1. The feature set is implemented and
recorded in the changelog.

Remaining work is qualification, not new scope:

- qualify linked-source re-pick/remove flows on a physical provider and across process death;
- run the API 30/33/36 emulator matrix and physical-device qualification, including router Wi-Fi,
  LocalOnlyHotspot, VPN and Bluetooth paths;
- record candidate results in `docs/release-evidence/1.3.0.md`.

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
