package com.gluttony.jobs;

import com.gluttony.core.Format;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.RejectedExecutionException;

final class ResourceGuard {
    static final long MIB = 1024L * 1024;
    record Space(long availableRam, long capacity, long free, long systemFree) {}
    interface Probe { Space read() throws IOException; }
    interface Lease extends AutoCloseable { void close(); }

    static class Busy extends RejectedExecutionException {
        Busy() { super("Resource pressure"); }
        Busy(Exception cause) { super("Cannot check resources", cause); }
    }

    static final class VolumeFull extends Busy {}

    private final Probe probe;
    private long reserved;

    ResourceGuard(Probe probe) { this.probe = probe; }

    static ResourceGuard configured() {
        if (!Boolean.getBoolean("gluttony.quota")) return new ResourceGuard(null);
        return new ResourceGuard(() -> {
            var volume = Files.getFileStore(Path.of(System.getProperty("java.io.tmpdir")));
            long ram;
            try (var lines = Files.lines(Path.of("/proc/meminfo"))) {
                ram = lines.filter(line -> line.startsWith("MemAvailable:"))
                        .mapToLong(line -> Long.parseLong(line.split("\\s+")[1]) * 1024L)
                        .findFirst().orElse(0);
            }
            return new Space(ram, volume.getTotalSpace(), volume.getUsableSpace(),
                    Files.getFileStore(Path.of("/")).getUsableSpace());
        });
    }

    boolean enabled() { return probe != null; }

    synchronized long check(Format format) {
        if (probe == null) return 0;
        long bytes = (format == Format.MP3 ? 400 : format == Format.MP4 ? 1200 : 1500) * MIB;
        try {
            var s = probe.read();
            if (s.availableRam < 350 * MIB || s.systemFree < 2048 * MIB
                    || s.capacity <= 0 || s.capacity > 4096 * MIB) throw new Busy();
            long required = Math.max(bytes, s.capacity * 15 / 100);
            if (s.free < required) throw new VolumeFull();
            if (s.free - reserved < required) throw new Busy();
        } catch (IOException | NumberFormatException e) {
            throw new Busy(e);
        }
        return bytes;
    }

    synchronized Lease reserve(Format format) {
        long bytes = check(format);
        reserved += bytes;
        return () -> {
            synchronized (this) { reserved -= bytes; }
        };
    }
}
