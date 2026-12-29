package com.gluttony.media;

import com.gluttony.core.Extractor;
import com.gluttony.core.Format;
import java.io.IOException;
import java.net.URI;
import java.util.List;

/** Metadata only. Implementations validate platform URLs and permissions before returning. */
public interface CdnSource extends Extractor {
    record Media(List<MediaFiles.Attachment> files, Post post, boolean thread) {
        public Media(List<MediaFiles.Attachment> files) { this(files, null, false); }
        public Media { files = List.copyOf(files); }
    }

    Media resolveMedia(URI url, Format format) throws IOException, InterruptedException;
}
