package com.mhrahmankwoshik.muxmpv;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

import org.junit.Test;

public class MpvSourceTest {

    private static final String HOME = "/data/data/com.termux/files/home";

    @Test
    public void absolutePathGoesThroughTermuxProvider() {
        assertEquals("content://com.termux.files" + HOME + "/movie.mkv",
                MpvSource.resolve(HOME + "/movie.mkv", HOME + "/movie.mkv", "/tmp"));
    }

    @Test
    public void relativePathIsResolvedAgainstWorkingDirectory() {
        assertEquals("content://com.termux.files" + HOME + "/videos/a.mp4",
                MpvSource.resolve("../videos/./a.mp4", null, HOME + "/downloads"));
    }

    @Test
    public void unsafeCharactersArePercentEncoded() {
        assertEquals("content://com.termux.files/storage/emulated/0/My%20Movies/%C3%A9t%C3%A9%20%231.mp4",
                MpvSource.resolve("/storage/emulated/0/My Movies/été #1.mp4", null, null));
    }

    @Test
    public void fileUrlIsDecodedThenReEncoded() {
        assertEquals("content://com.termux.files/sdcard/a%20b.mp4",
                MpvSource.resolve("file:///sdcard/a%20b.mp4", null, null));
    }

    @Test
    public void networkStreamsPassThrough() {
        assertEquals("https://example.com/v.mp4", MpvSource.resolve("https://example.com/v.mp4", null, null));
    }

    @Test
    public void ytdlDirectUrlComesFromStreamOpenFilename() {
        assertEquals("https://cdn.example/v.webm",
                MpvSource.resolve("https://youtu.be/xyz", "https://cdn.example/v.webm", HOME));
    }

    @Test
    public void ytdlEdlPicksTheVideoStream() {
        String video = "https://cdn.example/video?a=1,b=2;c";
        String audio = "https://cdn.example/audio";
        String edl = "edl://!no_clip;!delay_open,media_type=audio,codec=opus;%" + audio.length() + "%" + audio
                + ";!new_stream;!no_clip;!delay_open,media_type=video,codec=vp9,w=1920,h=1080;%"
                + video.length() + "%" + video + ";";
        assertEquals(video, MpvSource.resolve("https://youtu.be/xyz", edl, HOME));
    }

    @Test
    public void edlWithoutMediaTypesUsesFirstStream() {
        assertEquals("https://a.example/1.mp4",
                MpvSource.resolve("x", "edl://https://a.example/1.mp4,0,10;https://a.example/2.mp4", null));
    }

    @Test
    public void dashFragmentsAreUnsupported() {
        assertNull(MpvSource.resolve("https://youtu.be/xyz",
                "edl://!mp4_dash,init=https://x/init;https://x/seg1;https://x/seg2", null));
    }

    @Test
    public void unknownSchemesAreUnsupported() {
        assertNull(MpvSource.resolve("dvd://1", null, HOME));
        assertNull(MpvSource.resolve("relative.mp4", null, null));
    }

    @Test
    public void timeAndSpeedFormatting() {
        assertEquals("01:05", PlayerActivity.formatTime(65.9));
        assertEquals("1:00:00", PlayerActivity.formatTime(3600));
        assertEquals("1.0", PlayerActivity.formatSpeed(1.0));
        assertEquals("1.25", PlayerActivity.formatSpeed(1.25));
        assertEquals("1.5", PlayerActivity.formatSpeed(1.5));
    }
}
