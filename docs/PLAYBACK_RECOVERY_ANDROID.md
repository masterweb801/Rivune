# RIVUNE Android Playback Recovery

## Checkpoint contents
The MediaSession playback service writes a private SharedPreferences checkpoint containing:
- Current track ID and full track metadata, including stream and artwork URLs.
- A bounded queue window: up to five previous tracks, current track, and up to 24 upcoming tracks.
- Current playback position, volume, and play intent.
- Native shuffle cursor/session state, pending metadata, bounded metadata cache, and queued Next requests waiting for a batch.
- Native analytics play ID and qualifying listened-time progress.

The checkpoint is refreshed after player events and every five seconds during playback. It is local app data, not cloud storage. It survives Activity/WebView recreation, ordinary process death, and app upgrades. Clearing app data or uninstalling the app removes it.

## Restore sequence
1. NativePlaybackBridge connects to PlaybackService as soon as the bridge is constructed, before the WebView finishes loading.
2. PlaybackService.onCreate() restores the checkpoint, rebuilds trusted Media3 items, seeks to the saved position, and restores shuffle state without preparing or requesting audio. Restored sessions remain paused until an explicit Play command.
3. The trusted page loads and calls setNativeMode(true).
4. On webReady, Android does not replace a non-empty service queue with the page's old snapshot.
5. Android publishes the current trackId, currentTrack, queue IDs, queue metadata, position, duration, play state, shuffle/repeat state, and volume through onNativeStateChanged.
6. The first stale queueChanged snapshot after reconnection is ignored. Explicit track selection and subsequent user queue actions are accepted normally.

## Memory bounds
- Native bridge metadata cache: 120 track objects.
- Native shuffle metadata cache: 120 track objects.
- Native shuffle Media3 queue: at most 24 upcoming tracks plus the retained previous-history window.
- Normal bridge-managed Media3 queue: at most five previous tracks, current track, and 24 upcoming tracks.
- The full legacy API catalogue is not copied into the Android Java metadata map.

## Analytics
The server play-event.php endpoint requires a valid numeric track ID, a unique 8–80 character play ID, and at least 30 listened seconds. The service only reports while the WebView bridge is detached. It counts plausible forward position movement over plausible elapsed time, ignores seeks/stalls/buffering, and retries with the same play ID after request failures. When the WebView is active, the website's existing listener remains the sole analytics reporter.

## Task and exit behavior
- Backgrounding the Activity does not stop playback.
- Dismissing the Activity task from Recents no longer explicitly stops the MediaSession service.
- Explicit Back/Exit still stops the service and clears the saved checkpoint.
- Android/vendor battery policies can still terminate background work; checkpoint recovery restores the last saved state, but cannot guarantee uninterrupted audio through process termination.

## Device acceptance tests
1. Start a track and wait at least five seconds; force-stop the process using Android Settings or am force-stop, then reopen the app. Confirm the same track, metadata, position, queue and shuffle cursor restore.
2. Repeat while paused; confirm the track and position restore without automatically playing.
3. Recreate the WebView renderer while playing; confirm audio continues and the page receives the restored current track and metadata.
4. Swipe the Activity away from Recents while playing; confirm the media service continues playing and notification remains available.
5. Use explicit Back/Exit; confirm playback stops and the next launch does not restore the old session.
6. Keep the WebView active for 30+ seconds; confirm only the website listener submits analytics.
7. Destroy the WebView renderer and keep playback active for 30+ seconds; confirm the service reports one qualifying play.
8. Seek forward/backward, pause, buffer, and change tracks; confirm these actions do not manufacture 30 seconds of listened time.
9. Test with a library larger than 120 tracks and verify Android metadata/queue memory remains bounded.
10. Test offline startup and reconnect; confirm the service can restore its local checkpoint before the website becomes available.
11. Launch with a saved previously-playing checkpoint; confirm no audio request or playback error occurs before the user presses Play.
12. Press Play from the WebView and from the notification; confirm both explicitly prepare the restored item and start playback.
13. Load the page after the MediaSession has already connected; confirm the next audio request uses the current WebView User-Agent and cookies.