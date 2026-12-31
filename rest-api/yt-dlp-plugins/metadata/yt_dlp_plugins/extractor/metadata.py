"""Skip per-track image probes only for flat SoundCloud metadata searches."""
import json
import os
import sys
from itertools import islice

from yt_dlp.extractor.soundcloud import SoundcloudSearchIE


class MetadataIE(SoundcloudSearchIE, plugin_name="metadata"):
    def _extract_thumbnails(self, info):
        return []

    def _real_extract(self, url):
        if os.getenv("GLUTTONY_SEARCH_WORKER") != "1":
            return super()._real_extract(url)
        out = sys.stdout.buffer
        out.write(b"READY\n")
        out.flush()
        for line in sys.stdin.buffer:
            try:
                limit, term = json.loads(line)
                if limit not in (20, 50) or not 1 <= len(term) <= 150:
                    raise ValueError()
                playlist = super()._real_extract(f"scsearch{limit}:{term}")
                for track in islice(playlist["entries"], limit):
                    row = {key: track.get(key) for key in
                           ("id", "webpage_url", "title", "uploader", "license")}
                    out.write(json.dumps(row, ensure_ascii=False).encode("utf-8") + b"\n")
                    out.flush()
                out.write(b"DONE\n")
            except Exception:
                out.write(b"ERROR\n")
            out.flush()
        return self.playlist_result([])


__all__ = []
