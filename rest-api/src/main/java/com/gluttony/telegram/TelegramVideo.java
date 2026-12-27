package com.gluttony.telegram;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.regex.Pattern;

final class TelegramVideo {
    // Limit peak decoder memory on the small VPS even when several deliveries overlap.
    private static final Semaphore SLOT = new Semaphore(1, true);
    private static final Pattern VIDEO = Pattern.compile(
            "Video: h264 .*?yuv420p[(,].*? (\\d+)x(\\d+) .*?(\\d+) kb/s, ([0-9.]+) fps");

    static Path prepare(String ffmpeg, Path input) throws IOException {
        boolean animation = input.getFileName().toString().endsWith("animation.mp4");
        Path output = Files.createTempFile(input.getParent(), "stream-", animation ? "-animation.mp4" : ".mp4");
        boolean ready = false;
        try {
            long queued = System.nanoTime();
            SLOT.acquire();
            long started = System.nanoTime();
            try {
                var base = List.of(ffmpeg, "-nostdin", "-hide_banner", "-protocol_whitelist", "file",
                        "-threads", "1", "-i", input.toAbsolutePath().toString());
                String info = run(base, true);
                var command = new ArrayList<>(base);
                command.addAll(List.of("-map", "0:V:0", "-map_metadata", "-1", "-map_chapters", "-1"));
                if (!animation) command.addAll(List.of("-map", "0:a:0?"));
                int bitrate = videoBudget(info);
                boolean copyVideo = compatible(info) && Files.size(input) <= 49_000_000L;
                if (copyVideo) {
                    command.addAll(List.of("-c:v", "copy"));
                } else {
                    command.addAll(List.of("-filter_threads", "1", "-vf",
                            "scale=w='min(iw,if(gt(iw,ih),1920,1080))':h='min(ih,if(gt(iw,ih),1080,1920))':force_original_aspect_ratio=decrease:force_divisible_by=2:reset_sar=1",
                            "-fpsmax", "30", "-pix_fmt", "yuv420p", "-c:v", "libopenh264", "-threads", "1",
                            "-g", "60", "-b:v", bitrate + "k", "-maxrate", Math.min(5000, bitrate * 3 / 2) + "k", "-bufsize", "5M"));
                }
                String audio = animation ? "" : stream(info, "Audio:");
                boolean copyAudio = (copyVideo || bitrate == 3500) && audio.contains("Audio: aac (LC)")
                        && (audio.contains(" stereo") || audio.contains(" mono"));
                if (animation) {
                    command.add("-an");
                } else if (copyAudio) {
                    command.addAll(List.of("-c:a", "copy"));
                } else {
                    command.addAll(List.of("-c:a", "aac", "-ac", "2", "-b:a", "128k"));
                }
                command.addAll(List.of("-movflags", "+faststart", "-y", output.toAbsolutePath().toString()));
                run(command, false);
                if (Files.size(output) == 0 || Files.size(output) > 50_000_000L)
                    throw new IOException("Invalid Telegram MP4 size");
                System.getLogger(TelegramVideo.class.getName()).log(System.Logger.Level.INFO,
                        "timing job=" + input.getParent().getFileName() + " video=" + (copyVideo ? "copy" : "encode")
                        + " audio=" + (audio.isEmpty() ? "none" : copyAudio ? "copy" : "encode")
                        + " ffmpegQueueMs=" + (started - queued) / 1_000_000
                        + " ffmpegMs=" + (System.nanoTime() - started) / 1_000_000);
                ready = true;
                return output;
            } finally {
                SLOT.release();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException(e);
        } finally {
            if (!ready) Files.deleteIfExists(output);
        }
    }

    private static int videoBudget(String info) {
        var time = Pattern.compile("Duration: (\\d+):(\\d+):([0-9.]+)").matcher(info);
        if (!time.find()) return 3500;
        double seconds = 3600 * Double.parseDouble(time.group(1)) + 60 * Double.parseDouble(time.group(2))
                + Double.parseDouble(time.group(3));
        int rate = (int) (368000 / Math.max(1, seconds)) - 128;
        if (rate < 400) return 400;
        return Math.min(3500, rate);
    }

    private static String stream(String info, String type) {
        return info.lines().filter(line -> line.stripLeading().startsWith("Stream #") && line.contains(type))
                .findFirst().orElse("");
    }

    private static boolean compatible(String info) {
        var match = VIDEO.matcher(stream(info, "Video:"));
        if (!match.find()) return false;
        int w = Integer.parseInt(match.group(1)), h = Integer.parseInt(match.group(2));
        return Math.max(w, h) <= 1920 && Math.min(w, h) <= 1080
                && Integer.parseInt(match.group(3)) <= 5000 && Double.parseDouble(match.group(4)) <= 60;
    }

    private static String run(List<String> args, boolean probe) throws IOException, InterruptedException {
        var builder = new ProcessBuilder(args).redirectOutput(ProcessBuilder.Redirect.DISCARD);
        if (!probe) builder.redirectError(ProcessBuilder.Redirect.DISCARD);
        Process process = builder.start();
        try (var reader = Executors.newVirtualThreadPerTaskExecutor()) {
            var info = reader.submit(() -> {
                try (var in = process.getErrorStream()) {
                    byte[] data = in.readNBytes(65536);
                    in.transferTo(OutputStream.nullOutputStream());
                    return new String(data, StandardCharsets.UTF_8);
                }
            });
            try {
                // FFmpeg with only -i prints stream information and exits nonzero.
                if (!process.waitFor(probe ? 15 : 600, TimeUnit.SECONDS)) throw new IOException("FFmpeg timeout");
                if (!probe && process.exitValue() != 0) throw new IOException("Telegram MP4 conversion failed");
                return info.get();
            } catch (ExecutionException e) {
                throw new IOException(e);
            } finally {
                if (process.isAlive()) process.destroyForcibly().waitFor();
            }
        }
    }
}
