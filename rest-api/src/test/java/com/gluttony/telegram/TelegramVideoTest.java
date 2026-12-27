package com.gluttony.telegram;

import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class TelegramVideoTest {
    @Test
    void preservesCompatibleFullHd60AndAudio(@TempDir Path dir) throws Exception {
        String ffmpeg = System.getProperty("gluttony.ffmpeg");
        Path input = dir.resolve("sample.mp4");
        assertEquals(0, new ProcessBuilder(ffmpeg, "-nostdin", "-v", "error", "-f", "lavfi", "-i",
                "color=s=1920x1080:r=60:d=0.25", "-f", "lavfi", "-i", "sine=duration=0.25",
                "-c:v", "libopenh264", "-threads", "1", "-b:v", "2M", "-c:a", "aac", input.toString())
                .inheritIO().start().waitFor());
        Path result = TelegramVideo.prepare(ffmpeg, input);
        assertEquals(streamHash(ffmpeg, input), streamHash(ffmpeg, result));
    }

    private String streamHash(String ffmpeg, Path file) throws Exception {
        var process = new ProcessBuilder(ffmpeg, "-nostdin", "-v", "error", "-i", file.toString(),
                "-map", "0", "-c", "copy", "-f", "streamhash", "-").redirectError(ProcessBuilder.Redirect.INHERIT).start();
        String hashes = new String(process.getInputStream().readAllBytes());
        assertEquals(0, process.waitFor());
        assertEquals(2, hashes.lines().count());
        return hashes;
    }
}
