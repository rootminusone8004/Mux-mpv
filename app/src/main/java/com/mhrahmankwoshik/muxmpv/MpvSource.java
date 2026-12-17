package com.mhrahmankwoshik.muxmpv;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * Turns what mpv is playing into a URI the app's player can open.
 *
 * <p>Local files live in Termux's private storage, so they are read through Termux's own
 * content provider ({@code content://com.termux.files/<absolute path>}), which serves files
 * under Termux's home and shared storage to apps holding the RUN_COMMAND permission.
 * Network streams are opened directly; for yt-dlp sources mpv's
 * {@code stream-open-filename} holds the resolved URL or an EDL list of streams, from which
 * the video stream is taken.
 */
public final class MpvSource {

    public static final String TERMUX_FILES_AUTHORITY = "com.termux.files";

    private static final Pattern SCHEME = Pattern.compile("^[A-Za-z][A-Za-z0-9+.-]*://.*");

    private MpvSource() {}

    /**
     * @param path       mpv's {@code path} property
     * @param streamOpen mpv's {@code stream-open-filename}, or null
     * @param cwd        mpv's {@code working-directory}, used for relative paths
     * @return a URI string, or null when the source can't be shown
     */
    public static String resolve(String path, String streamOpen, String cwd) {
        String source = (streamOpen != null && !streamOpen.isEmpty()) ? streamOpen : path;
        if (source == null || source.isEmpty()) return null;

        if (source.startsWith("edl://")) return videoFromEdl(source.substring("edl://".length()));

        if (SCHEME.matcher(source).matches()) {
            String scheme = source.substring(0, source.indexOf(':')).toLowerCase(Locale.ROOT);
            switch (scheme) {
                case "http":
                case "https":
                case "rtsp":
                case "rtmp":
                    return source;
                case "file":
                    return termuxContentUri(decodePercent(source.substring("file://".length())));
                default:
                    return null;
            }
        }
        if (source.startsWith("file:")) return termuxContentUri(decodePercent(source.substring(5)));

        String absolute = source.startsWith("/") ? source : join(cwd, source);
        return absolute == null ? null : termuxContentUri(normalize(absolute));
    }

    /** {@code content://com.termux.files} followed by the percent-encoded absolute path. */
    public static String termuxContentUri(String absolutePath) {
        if (absolutePath == null || !absolutePath.startsWith("/")) return null;
        return "content://" + TERMUX_FILES_AUTHORITY + encodePath(absolutePath);
    }

    private static String join(String dir, String name) {
        if (dir == null || dir.isEmpty()) return null;
        return dir.endsWith("/") ? dir + name : dir + "/" + name;
    }

    /** Collapses "." and ".." segments and doubled slashes. */
    static String normalize(String absolute) {
        List<String> parts = new ArrayList<>();
        for (String part : absolute.split("/")) {
            if (part.isEmpty() || part.equals(".")) continue;
            if (part.equals("..")) {
                if (!parts.isEmpty()) parts.remove(parts.size() - 1);
            } else {
                parts.add(part);
            }
        }
        return "/" + String.join("/", parts);
    }

    static String encodePath(String path) {
        StringBuilder out = new StringBuilder();
        for (byte b : path.getBytes(StandardCharsets.UTF_8)) {
            int c = b & 0xff;
            if ((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9')
                    || c == '-' || c == '.' || c == '_' || c == '~' || c == '/') {
                out.append((char) c);
            } else {
                out.append('%').append(String.format(Locale.ROOT, "%02X", c));
            }
        }
        return out.toString();
    }

    static String decodePercent(String s) {
        byte[] in = s.getBytes(StandardCharsets.UTF_8);
        byte[] out = new byte[in.length];
        int n = 0;
        for (int i = 0; i < in.length; i++) {
            if (in[i] == '%' && i + 2 < in.length) {
                int hi = Character.digit(in[i + 1], 16);
                int lo = Character.digit(in[i + 2], 16);
                if (hi >= 0 && lo >= 0) {
                    out[n++] = (byte) (hi * 16 + lo);
                    i += 2;
                    continue;
                }
            }
            out[n++] = in[i];
        }
        return new String(out, 0, n, StandardCharsets.UTF_8);
    }

    // ---- EDL -------------------------------------------------------------------------------

    /**
     * Picks the video stream out of an mpv EDL list, as written by mpv's ytdl hook:
     * {@code !no_clip;!delay_open,media_type=video;%LEN%https://...;!new_stream;...}.
     * Returns null for fragmented (DASH) streams, which only mpv can stitch together.
     */
    static String videoFromEdl(String edl) {
        List<List<List<String>>> streams = new ArrayList<>();
        List<List<String>> current = new ArrayList<>();
        streams.add(current);
        for (List<String> entry : parseEdl(edl)) {
            if (entry.isEmpty()) continue;
            if (entry.get(0).equals("!new_stream")) {
                current = new ArrayList<>();
                streams.add(current);
            } else {
                current.add(entry);
            }
        }

        List<List<String>> chosen = null;
        for (List<List<String>> stream : streams) {
            String type = mediaType(stream);
            if ("video".equals(type)) {
                chosen = stream;
                break;
            }
            if (chosen == null && (type == null || type.isEmpty())) chosen = stream;
        }
        if (chosen == null) return null;

        for (List<String> entry : chosen) {
            String first = entry.get(0);
            if (first.equals("!mp4_dash")) return null;
            if (first.startsWith("!")) continue;
            String file = first.contains("=") && first.startsWith("file=")
                    ? first.substring(5) : first;
            if (file.startsWith("edl://")) return videoFromEdl(file.substring(6));
            return resolve(file, null, null);
        }
        return null;
    }

    private static String mediaType(List<List<String>> stream) {
        for (List<String> entry : stream) {
            if (!entry.get(0).equals("!delay_open")) continue;
            for (String param : entry) {
                if (param.startsWith("media_type=")) return param.substring("media_type=".length());
            }
        }
        return null;
    }

    /** Splits EDL text into entries (';') of parameters (','), honouring %LEN% quoting. */
    static List<List<String>> parseEdl(String edl) {
        byte[] b = edl.getBytes(StandardCharsets.UTF_8);
        List<List<String>> entries = new ArrayList<>();
        List<String> entry = new ArrayList<>();
        StringBuilder param = new StringBuilder();
        int i = 0;
        while (i < b.length) {
            byte c = b[i];
            if (c == '%') {
                int end = i + 1;
                while (end < b.length && b[end] >= '0' && b[end] <= '9') end++;
                if (end > i + 1 && end < b.length && b[end] == '%') {
                    int len = Integer.parseInt(new String(b, i + 1, end - i - 1, StandardCharsets.US_ASCII));
                    int start = end + 1;
                    int stop = Math.min(b.length, start + len);
                    param.append(new String(b, start, stop - start, StandardCharsets.UTF_8));
                    i = stop;
                    continue;
                }
            }
            if (c == ',' || c == ';' || c == '\n') {
                entry.add(param.toString());
                param.setLength(0);
                if (c != ',') {
                    entries.add(trimEntry(entry));
                    entry = new ArrayList<>();
                }
                i++;
                continue;
            }
            // Multi-byte UTF-8 sequences: copy the whole code point.
            int len = (c & 0x80) == 0 ? 1 : (c & 0xE0) == 0xC0 ? 2 : (c & 0xF0) == 0xE0 ? 3 : 4;
            len = Math.min(len, b.length - i);
            param.append(new String(b, i, len, StandardCharsets.UTF_8));
            i += len;
        }
        if (param.length() > 0 || !entry.isEmpty()) {
            entry.add(param.toString());
            entries.add(trimEntry(entry));
        }
        return entries;
    }

    private static List<String> trimEntry(List<String> entry) {
        List<String> out = new ArrayList<>();
        for (String p : entry) {
            String t = p.trim();
            if (!t.isEmpty() || !out.isEmpty()) out.add(t);
        }
        while (!out.isEmpty() && out.get(out.size() - 1).isEmpty()) out.remove(out.size() - 1);
        return out;
    }
}
