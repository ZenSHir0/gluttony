"""Skip per-track image probes only for flat SoundCloud metadata searches."""
from yt_dlp.extractor.soundcloud import SoundcloudSearchIE


class MetadataIE(SoundcloudSearchIE, plugin_name="metadata"):
    def _extract_thumbnails(self, info):
        return []


__all__ = []
