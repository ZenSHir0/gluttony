package com.gluttony.license;

import com.gluttony.core.ExtractionException;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class MediaLicenseTest {
    @Test
    void bindsFilterToIdAndExactLabel() throws Exception {
        assertEquals("id=123 & license=Public Domain", MediaLicense.downloadFilter("123", "Public Domain"));
        assertThrows(ExtractionException.class, () -> MediaLicense.downloadFilter("123", "all-rights-reserved"));
        assertThrows(ExtractionException.class, () -> MediaLicense.downloadFilter("123", "NA"));
        assertThrows(ExtractionException.class, () -> MediaLicense.downloadFilter("123", "CC0 & other"));
    }

    @Test
    void requiresSeparateCaptionLine() throws Exception {
        MediaLicense.requireForVideo("Example\nLicense: CC0 1.0");
        assertThrows(ExtractionException.class, () -> MediaLicense.requireForVideo("Not public domain"));
        assertThrows(ExtractionException.class, () -> MediaLicense.requireForVideo(""));
    }
}
