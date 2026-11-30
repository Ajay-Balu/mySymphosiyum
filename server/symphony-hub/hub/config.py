"""Settings, all from environment variables (set in the compose file)."""
import json
import os


def _env(name, default=""):
    return os.environ.get(name, default).strip()


class Settings:
    def __init__(self):
        # Shared secret the app sends as `X-Hub-Token` (or `Authorization: Bearer ...`).
        self.token = _env("HUB_TOKEN")
        self.data_dir = _env("DATA_DIR", "/data")
        self.db_path = os.path.join(self.data_dir, "hub.sqlite3")

        # Song Drop (same compose network -> http://songdrop:8091)
        self.songdrop_url = _env("SONGDROP_URL", "http://songdrop:8091").rstrip("/")
        # Song Drop's download archive (mounted read-only) - lines like "youtube <videoId>"
        self.songdrop_archive = _env("SONGDROP_ARCHIVE", "/songdrop-data/archive.txt")
        # Prefix of Song Drop's file paths that equals Navidrome's library root
        self.songdrop_music_root = _env("SONGDROP_MUSIC_ROOT", "/music").rstrip("/")
        # Where the hub sees the music library (read-write for tags and lyrics)
        self.music_dir = _env("MUSIC_DIR", "/music").rstrip("/")
        # Navidrome's music folder inside its own container (real paths start with it)
        self.navidrome_music_root = _env("NAVIDROME_MUSIC_ROOT", "/music").rstrip("/")

        # Navidrome (Subsonic API). Admin user, needed for startScan.
        self.navidrome_url = _env("NAVIDROME_URL", "http://navidrome:4533").rstrip("/")
        self.navidrome_user = _env("NAVIDROME_USER")
        self.navidrome_pass = _env("NAVIDROME_PASS")

        # Download tracker
        self.poll_seconds = float(_env("POLL_SECONDS", "4"))
        self.link_timeout_seconds = float(_env("LINK_TIMEOUT_SECONDS", "900"))

        # History rules
        # A play "counts" once this much of the song was heard (scrobble rule: half or 4 min).
        self.count_min_fraction = 0.5
        self.count_max_ms = 240_000
        # A new listening session starts after this much silence or a change of source.
        self.session_gap_ms = 30 * 60_000
        # A playlist/album session counts as one play after N counted songs or M listening time.
        self.session_min_songs = 3
        self.session_min_ms = 10 * 60_000

        # AI: OpenAI-compatible providers tried in order; within a provider, models in order.
        # AI_BASE_URL / AI_API_KEY / AI_MODELS = the first provider (FreeLLMAPI).
        # AI_FALLBACKS = JSON list of {"name","base_url","api_key","models":[...]} tried after it.
        self.ai_timeout = float(_env("AI_TIMEOUT", "35"))
        providers = []
        if _env("AI_BASE_URL"):
            providers.append({
                "name": _env("AI_NAME", "FreeLLMAPI"),
                "base_url": _env("AI_BASE_URL").rstrip("/"),
                "api_key": _env("AI_API_KEY"),
                "models": [m.strip() for m in _env("AI_MODELS", "auto").split(",") if m.strip()],
            })
        try:
            for p in json.loads(_env("AI_FALLBACKS", "[]") or "[]"):
                if p.get("base_url"):
                    providers.append({"name": p.get("name") or p["base_url"], "base_url": p["base_url"].rstrip("/"),
                                      "api_key": p.get("api_key", ""), "models": p.get("models") or ["auto"]})
        except ValueError:
            pass
        self.ai_providers = providers

        # Optional catalog / recognition keys
        self.lastfm_api_key = _env("LASTFM_API_KEY")
        self.acoustid_api_key = _env("ACOUSTID_API_KEY")
        self.audd_api_token = _env("AUDD_API_TOKEN")
        self.user_agent = "SymphonyHub/0.2 (personal mySymphosiyum player)"


settings = Settings()
