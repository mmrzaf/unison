# Changelog

## 1.3.1

A stabilization release. The library, playlists and audio from 1.3.0 are kept.

### Library

- All Music and both song pickers load the whole library while scrolling. They previously stopped at
  the first loaded page, so songs beyond it were reachable only through search or Select all.
- Checking whether a track is available no longer deletes its partial download, so an interrupted
  transfer resumes from its stored offset again.
- Adding a temporary song to the library keeps it. It previously still expired with the temporary copy.
- Imported M3U playlists take their name from the document instead of the provider's internal id, and
  exported playlists keep names written in any script.
- Linked songs are re-checked once after a folder import settles instead of after every imported song.

### Room and playback

- A playback reference that arrives inside a command's lead time no longer replaces that command with
  a second, early seek. A phone with an empty queue no longer issues a pause every second.
- Clock probes are stamped when they arrive, so a busy phone no longer mistakes its own queueing for
  network delay.
- A transport command that arrives exactly as the debounce window closes is no longer lost.
- Rooms found nearby stay on Home. The list used to empty itself about a second after the search ended,
  when the idle service stopped.
- Searching again while a room is still being resolved finds that room.
- Room codes and song counts accept digits typed in any script.

### Interface

- The local connection shows its Wi-Fi password, on Home and in the Listeners sheet. Without it no
  other phone could join the network.
- The import banner sits below the content instead of covering Back, Settings and the room menu.
- Player controls no longer shift under the finger while a transport command settles, and the player
  shows one progress bar instead of two.
- On right-to-left phones the seek bar follows the finger, and transport buttons keep their usual
  order. The seek bar also works with screen readers and keeps the song's duration visible while
  seeking is unavailable.
- Song actions in All Music open as the same menu used elsewhere and list only what applies to that
  song. Cancelling "Add to playlist" no longer leaves selection mode on.
- Adding songs from an empty library offers to choose audio files.
- One wording for media that is on its way ("Preparing"), and one message per transfer failure.
- Song titles, artists and counts read correctly on right-to-left phones, whatever script they use.
- Queue search and options sit next to the Queue title, and reordering ends with a visible Done button.
- The player says PAUSED while paused and no longer claims a song is playing while it is still being
  prepared. A song without an artist no longer shows a hint to choose one.
- Durations and sizes use the same digits as the rest of the app on phones set to other languages.
- Rows move aside by their real height while a queue or playlist is reordered.
- A linked song whose file is gone says so instead of cutting the message off.
- Each row in a selection list is one checkbox for screen readers.
- Android 11 phones get a complete color scheme instead of Material's purple defaults.

### Compatibility

- Wire protocol and local data format are unchanged from 1.3.0.

## 1.3.0

Unison: local-first, synchronized music playback across nearby Android phones.

### Local library and linked music

- 1.3.0 is a fresh local-data baseline. Upgrading from 1.2.0 clears the local library, playlists and
  managed audio; wire protocol remains Protocol 1.
- Eligible local documents chosen through the picker, folder tree or M3U folder are linked in place
  with one explicit source per track, validated by size and modification time before playback or
  upload. Changed or missing files surface a Locate file or Remove action; re-picking requires the
  same content hash. Linked files can also be copied into Unison-owned storage.
- Share-intent and received tracks stay managed copies. Persisted SAF grants are reconciled at startup
  and capped below the platform limit, and temporary linked grants are released when the source
  expires.
- Unified import destination sheet for picker, share, M3U and recursive SAF folder imports. Duplicate
  track ids are skipped and reported across imports, playlists and the room queue. Re-importing an
  eligible local document that was previously managed converts it to a linked source and removes
  the managed copy.
- Import results report what the import itself did: songs linked, copied, and skipped as duplicates.
  When files are copied only because Android's remembered-file budget is used up (256 grants; a
  folder counts as one), the message says so and points to folder import, which links any number of
  files under one grant.
- Linked-source checks read the provider's size and modification time and open a document only when
  the provider omits them, so validating a large library does not touch every file. Resumed linked
  uploads seek instead of re-reading the prefix.
- Folder imports and oversized queue additions offer All / First N / Random N selection. Random N
  selects across the full source and shuffles insertion order with a seeded RNG.

### Playback and reliability

- Player-facing queue refresh and local source resolution live in a playback director backed by one
  descriptor-based playback/upload source abstraction for managed files and linked documents.
- Correctness hardening across the room actor and session provenance, atomic source
  publication/deletion, storage verification races, network EOF/address/admission lifecycle,
  canonical command bookkeeping, snapshot recovery, synchronization reporting, retry deadlines,
  probe demand scoping and bounded transfer bookkeeping.
- Diagnostics show local time and guard failed share operations; unknown track durations display as
  unknown; selection and playback controls retain accessibility and touch-target sizing.

### Compatibility

- Wire protocol: Protocol 1. Local database schema: 1 (fresh 1.3.0 baseline).
- Android 11 (API 30) or newer; target API 33.

## 1.2.0

Unison: local-first, synchronized music playback across nearby Android phones.

### Features

- Create a room on one phone; nearby phones discover it and join with a four-digit room code.
- Every listener plays a verified local copy of the same track; Unison never streams audio between
  phones. Missing tracks transfer directly over the local network and are SHA-256 verified before they
  become playable.
- Shared room queue and transport (play, pause, seek, skip, repeat, shuffle, move, remove) decided
  by the coordinator and applied at a synchronized moment on every phone.
- Continuous drift correction against the coordinator's clock, with automatic recovery after a
  temporary connectivity loss and a visible manual rejoin when the system takes audio away for good.
- Local library, playlists, M3U export, share-sheet and file-picker imports, and a configurable
  retention policy for received tracks.
- Local-only structured diagnostics; no accounts, cloud service, analytics, advertising or relay.

### Interface and accessibility

- Dialog fields take focus when opened and submit from the keyboard's Done key; blank names are
  rejected.
- Buttons and checkbox rows expose their roles to screen readers, drag handles meet the 48 dp touch
  target, and the room code is announced digit by digit.

### Reliability and stability

- One room actor owns all room state. Playback preparation, media readiness, transfer demands and
  recovery run as actor turns; the player effect queue only executes already-decided player work, and
  the clock mapping is published as an immutable snapshot. Locks remain only at genuinely
  concurrent boundaries (admission, the ingress fence, the session-job registry), and a source-tree
  check rejects new locks or concurrent maps in the room package.
- The peer transport is a port (`PeerNetwork`) with a socket implementation; the whole room runtime
  runs unchanged on a JVM multi-peer harness with virtual time.
- Leaving a room flushes the leave frame before the connection closes, so participants never
  reconnect to a room that has ended.
- Shutdown stops the actor before tearing down the state it owns; a sticky service restart
  re-evaluates the idle stop.
- The player waits for a scheduled command with a millisecond-rounded delay instead of spinning.
- Cache cleanup pages through the library, NSD resolution is serialized for the platform's single
  in-flight resolve, and a corrupt settings store is reported in diagnostics instead of silently
  regenerating the device identity.

### Compatibility

- Wire protocol: Protocol 1. Local data: format v1 (Room schema 1). These are fixed by this release.
- Android 11 (API 30) or newer; target API 33.
- Qualified on emulators and the JVM multi-peer harness. Hotspot, real-LAN, VPN and Bluetooth paths
  have not been exercised on physical devices for this release.
