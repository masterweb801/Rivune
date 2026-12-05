package com.logicrealm.rivune;

import android.net.Uri;

import androidx.media3.common.MediaItem;
import androidx.media3.common.MediaMetadata;
import androidx.media3.common.MimeTypes;

import org.json.JSONException;
import org.json.JSONObject;

import java.net.URI;

/**
 * Shared track helpers for the playback bridge (Activity side) and the
 * shuffle coordinator (service side). Every URL that reaches Media3 passes
 * through {@link #resolve(String, String)}, so only https URLs on the trusted
 * RIVUNE host can ever be played or used as artwork.
 */
final class TrackMedia {
    static final String TRUSTED_HOST = "rivune.page.gd";
    static final String BASE_URL = "https://" + TRUSTED_HOST + "/";

    private static final String ID_PATTERN = "[A-Za-z0-9_-]{1,128}";

    private TrackMedia() {}

    static boolean isTrustedPage(String url) {
        if (url == null) return false;
        try {
            return isTrusted(new URI(url));
        } catch (Exception error) {
            return false;
        }
    }

    private static boolean isTrusted(URI uri) {
        return uri != null
                && "https".equalsIgnoreCase(uri.getScheme())
                && TRUSTED_HOST.equalsIgnoreCase(uri.getHost())
                && uri.getUserInfo() == null
                && (uri.getPort() == -1 || uri.getPort() == 443);
    }

    /** Returns a validated track ID or null. */
    static String id(JSONObject track) {
        if (track == null) return null;
        Object value = track.opt("id");
        if (value == null || value == JSONObject.NULL) return null;
        String id = String.valueOf(value);
        return id.matches(ID_PATTERN) ? id : null;
    }

    /** Track IDs are integers on the website; keep them numeric in JSON. */
    static Object jsonId(String id) {
        if (id != null && id.matches("[0-9]{1,18}")) {
            try {
                return Long.parseLong(id);
            } catch (NumberFormatException ignored) {
                // Fall through and keep the identifier as a string.
            }
        }
        return id;
    }

    /** org.json turns JSON null into the string "null"; avoid that. */
    static String text(JSONObject object, String key, String fallback) {
        if (object == null || object.isNull(key)) return fallback;
        String value = object.optString(key, fallback);
        return value == null ? fallback : value;
    }

    /**
     * Resolves a possibly relative URL against the trusted page (or the site
     * root) and returns it only when it points at the trusted RIVUNE host.
     */
    static String resolve(String raw, String pageUrl) {
        if (raw == null || raw.trim().isEmpty()) return null;
        try {
            URI base = new URI(isTrustedPage(pageUrl) ? pageUrl : BASE_URL);
            URI resolved = base.resolve(new URI(raw.trim())).normalize();
            if (!isTrusted(resolved)
                    || resolved.getPath() == null
                    || !resolved.getPath().startsWith("/")) {
                return null;
            }
            return resolved.toASCIIString();
        } catch (Exception error) {
            return null;
        }
    }

    static MediaItem toMediaItem(JSONObject track, String pageUrl) {
        String id = id(track);
        if (id == null) return null;
        String streamUrl = resolve(
                text(track, "stream_url", text(track, "streamUrl", "")), pageUrl);
        if (streamUrl == null) return null;
        String artworkUrl = resolve(text(track, "artwork_url", ""), pageUrl);

        MediaMetadata.Builder metadata = new MediaMetadata.Builder()
                .setTitle(text(track, "title", "RIVUNE track"))
                .setArtist(text(track, "artist", ""))
                .setAlbumTitle(text(track, "album", ""));
        if (artworkUrl != null) metadata.setArtworkUri(Uri.parse(artworkUrl));

        Uri streamUri = Uri.parse(streamUrl);
        return new MediaItem.Builder()
                .setMediaId(id)
                .setUri(streamUri)
                // RIVUNE's library is MP3; stream.php has no file extension.
                .setMimeType(MimeTypes.AUDIO_MPEG)
                // Survives the session IPC, so the stream URL can be read back.
                .setRequestMetadata(new MediaItem.RequestMetadata.Builder()
                        .setMediaUri(streamUri)
                        .build())
                .setMediaMetadata(metadata.build())
                .build();
    }

    /** Website-shaped track object rebuilt from a queued media item. */
    static JSONObject toJson(MediaItem item) throws JSONException {
        JSONObject track = new JSONObject();
        track.put("id", jsonId(item.mediaId));
        MediaMetadata metadata = item.mediaMetadata;
        track.put("title", metadata.title == null ? "" : metadata.title.toString());
        track.put("artist", metadata.artist == null ? "" : metadata.artist.toString());
        track.put("album", metadata.albumTitle == null ? "" : metadata.albumTitle.toString());
        Uri streamUri = item.requestMetadata.mediaUri;
        track.put("stream_url", streamUri == null
                ? "stream.php?id=" + item.mediaId : streamUri.toString());
        track.put("artwork_url", metadata.artworkUri == null
                ? JSONObject.NULL : metadata.artworkUri.toString());
        return track;
    }
}
