# Privacy policy

Unison operates locally and does not require an account.

## Data stored on the device

Unison may store imported audio, linked-file descriptors and persisted document grants, track metadata,
playlists, a generated peer identity, display name, recent room diagnostic state, temporary received
tracks, and local structured diagnostic logs. Eligible local music chosen through Unison's picker,
folder tree, or M3U folder is linked and read in place from the provider; Unison stores its URI, persisted
read grant, size, and modification time, not a copy. Share-intent and received tracks are stored as
app-owned managed copies. Diagnostic records are app-private, bounded/rotated, sanitized, and never
uploaded automatically. The user can explicitly view current-room records and copy a filtered NDJSON
view. The diagnostics console's **Clear view** action clears the current in-memory view; already-persisted
app-private NDJSON remains subject to the documented bounded rotation/retention policy rather than being
presented as secure erasure. Managed audio is stored in the application's private directory. Android
backups are disabled.

## Local communication

When a room is active, Unison advertises and discovers local services, exchanges peer names and
local addresses, synchronizes room state, and transfers assigned audio directly between
participating devices. This traffic stays on the private network selected by the user. Public
network addresses are rejected.

## External services

Unison contains no cloud account, remote API, analytics, advertising, telemetry, billing, store
delivery, or hosted Google runtime service integration. Android's `INTERNET` permission is required
for private TCP sockets; it does not grant Unison a configured remote destination.

## User control

Users select imported files through Android's picker, folder picker, M3U/M3U8, or share sheet, can
keep or remove temporary tracks, can locate a changed linked file again or remove it, can copy a linked
file into app-owned storage, can clear local temporary content, and can uninstall the application to
remove app-private data. Removing a linked track or expiring a temporary linked source releases its
persisted grant when no other track uses that grant. Files exported through Android's document UI are
created only at the destination the user selects.
