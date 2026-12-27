package com.gluttony.jobs;

import com.gluttony.core.Format;
import org.junit.jupiter.api.Test;
import java.io.IOException;
import java.util.concurrent.atomic.AtomicReference;
import static com.gluttony.jobs.ResourceGuard.MIB;
import static org.junit.jupiter.api.Assertions.*;

class ResourceGuardTest {
    private static ResourceGuard.Space space(long ram, long free) {
        return new ResourceGuard.Space(ram * MIB, 4000 * MIB, free * MIB, 3000 * MIB);
    }

    @Test
    void checksPressureAgainAtStartAndRecovers() {
        var current = new AtomicReference<>(space(500, 3000));
        var guard = new ResourceGuard(current::get);
        guard.check(Format.MP3);
        current.set(space(349, 3000));
        assertThrows(ResourceGuard.Busy.class, () -> guard.reserve(Format.MP3));
        current.set(space(500, 599));
        assertThrows(ResourceGuard.Busy.class, () -> guard.check(Format.MP3));
        current.set(space(350, 600));
        assertEquals(400 * MIB, guard.check(Format.MP3));
        current.set(new ResourceGuard.Space(500 * MIB, 4000 * MIB, 3000 * MIB, 1024 * MIB));
        assertThrows(ResourceGuard.Busy.class, () -> guard.check(null));
    }

    @Test
    void releasesBudgetEvenOnFailure() {
        var guard = new ResourceGuard(() -> space(500, 2000));
        assertThrows(IOException.class, () -> {
            try (var lease = guard.reserve(Format.MP4)) {
                assertThrows(ResourceGuard.Busy.class, () -> guard.reserve(Format.MP4));
                assertEquals(400 * MIB, guard.check(Format.MP3));
                throw new IOException();
            }
        });
        assertEquals(1500 * MIB, guard.check(null));
        assertEquals(1500 * MIB, guard.check(Format.ZIP));
    }

    @Test
    void unavailableProbeStopsNewDownloads() {
        var guard = new ResourceGuard(() -> { throw new IOException(); });
        assertThrows(ResourceGuard.Busy.class, () -> guard.check(Format.MP4));
    }
}
