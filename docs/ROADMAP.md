# Roadmap

This roadmap describes direction, not promises or deadlines. Current candidate evidence belongs in
[`release-evidence/`](release-evidence/README.md); completed implementation work belongs in the
changelog rather than remaining as future roadmap work.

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
