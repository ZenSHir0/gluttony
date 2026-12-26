rootProject.name = "gluttony"

include(
    "core-api",
    "license-policy",
    "extractors:extractor-soundcloud",
    "extractors:common",
    "extractors:extractor-youtube",
    "extractors:extractor-tiktok",
    "extractors:extractor-twitter",
    "extractors:extractor-instagram",
    "processing",
    "storage",
    "job-orchestrator",
    "rest-api"
)
