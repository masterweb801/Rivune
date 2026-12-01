# RIVUNE Android Native Shuffle

## Scope
This implementation moves cursor-based shuffle ownership into the Android Media3 playback service. The WebView starts sessions and renders native state; it does not fetch future shuffle batches.

## Runtime flow
1. Website sends `playTrack` with one selected track and `shuffleSession` seed.
2. `NativePlaybackBridge` loads that selected item and forwards the seed to `PlaybackService`.
3. `NativeShuffleEngine` requests `api-shuffle.php?mode=batch&limit=24...` on a dedicated single-thread executor.
4. The engine saves the response cursor fields before locally shuffling the returned metadata list.
5. It appends Media3 items, prefetching when five upcoming items remain.
6. Once the server reports cycle completion, it requests a new random starting item and avoids the currently playing ID.
7. Native state callbacks include queue IDs and corresponding track metadata so the page can reconstruct its UI after reconnect.
8. Next commands are handled by the native shuffle engine: if no upcoming Media3 item exists yet, the requested skip is queued until the next metadata batch arrives, then applied exactly once.

## Reliability and limits
- One network request is active at a time.
- Connect/read timeouts are 8/12 seconds.
- Failed requests use bounded exponential backoff up to 60 seconds; maintenance-mode 503 responses retry after 60 seconds.
- Existing queued audio is not cleared on network errors.
- Only JSON metadata is prefetched; audio remains streamed by Media3.
- Stream and artwork URLs must resolve to HTTPS on `rivune.page.gd`.
- Audio request headers are resolved at each DataSource open, so a WebView cookie or User-Agent that becomes available after service creation is still applied to subsequent stream requests.
- The audio pipeline does not force an MP3 extractor from metadata; Media3 inspects the actual response bytes. Playback errors include nested HTTP status and response Content-Type/Content-Length diagnostics when available.
- Up to five previous Media3 items are retained for the Previous control; metadata cache is capped at 120 entries. The Media3 queue is capped at 24 upcoming items; overflow from a fetched batch is held as JSON metadata until queue capacity opens. Tracks already in the current/upcoming native queue or pending metadata are not appended again. Previous-history items do not block a small catalogue from starting its next cycle.
- Media3's built-in shuffle mode remains disabled.
- WebView `queueChanged` snapshots cannot overwrite an active native shuffle queue.
- A Next press at an empty queue is retained while a batch is loading and applied when an upcoming item arrives; pending Next presses are checkpointed and bounded to 24.
- The Android notification advertises a dedicated Next session command so its control remains visible even when the current shuffle queue has no upcoming item yet. The command routes to `NativeShuffleEngine.requestNext()` while shuffle is active and to the ordinary Media3 queue otherwise.
- A one-track catalogue stops prefetching instead of repeatedly requesting the same track. If a new-cycle random result is already current, upcoming, or pending, the engine waits for a player transition rather than repeatedly querying the API. HTTP 404/410 for a queued track is skipped when another item is available; if the queue is empty, the engine waits for the next batch to resume playback.
- Cursor/session state, pending metadata, and pending Next requests are included in the service playback checkpoint for process-death recovery.

## Files
- `NativeShuffleEngine.java`: cursor API client, batch ordering, prefetch, retries, history pruning.
- `PlaybackService.java`: service-owned engine lifecycle and bridge-facing accessors.
- `NativePlaybackBridge.java`: seed handling, stale snapshot protection, queue metadata callback.
- `app/build.gradle`: APK version increment to 1.0.9 (versionCode 10).

## Build
From the Android project root:
```sh
gradle clean assembleDebug
```
For a signed release, retain the existing `RIVUNE_STORE_FILE`, `RIVUNE_STORE_PASSWORD`, `RIVUNE_KEY_ALIAS`, and `RIVUNE_KEY_PASSWORD` Gradle properties and run:
```sh
gradle clean assembleRelease
```

## Acceptance tests
1. Start Random; confirm the website sends one selected track and the app requests cursor batches.
2. Let playback run until the service has appended at least two batches.
3. Destroy/recreate the WebView renderer while playing; confirm audio and batch fetching continue.
4. Reopen the page; confirm current track, queue metadata, position, and shuffle state are restored without resetting the cursor.
5. Confirm no repeated IDs within a cycle when the catalogue is unchanged.
6. Test fewer than 24 tracks, an empty catalogue, maintenance 503, offline recovery, and a deleted track.
7. Turn shuffle off and verify ordinary website-managed playback remains functional.
8. Confirm no audio files are downloaded by the shuffle engine.
9. Press Next before the first shuffle batch returns; confirm the request is held and exactly one next track starts when metadata arrives.
10. Launch with a saved session; confirm checkpoint restoration does not start an audio network request until Play is explicitly pressed.
10. Press Next repeatedly with a short queue; confirm each request advances one track, with no lost or double skips.
11. Confirm the website forwards Next even if its reconstructed queue is temporarily empty.
12. Confirm the Android notification exposes Next while the first shuffle batch is loading and that it uses the same native shuffle request path.
13. Turn shuffle off and confirm the notification Next action advances the ordinary Media3 queue.
