"""Song recognition from a short recording: ShazamIO -> AcoustID -> AudD (first match wins).

ShazamIO is free and unofficial; AcoustID needs ACOUSTID_API_KEY (free) and works best on clean audio;
AudD needs AUDD_API_TOKEN (paid after a small free allowance).
"""
import asyncio
import logging
import os
import subprocess
import tempfile

import httpx

from .config import settings

log = logging.getLogger("hub.recognize")


def to_wav(src):
    """Convert any phone recording to 16 kHz mono WAV (what fingerprinting likes)."""
    dst = src + ".wav"
    subprocess.run(["ffmpeg", "-y", "-loglevel", "error", "-i", src, "-ac", "1", "-ar", "16000", dst],
                   check=True, timeout=60)
    return dst


def shazam(path):
    from shazamio import Shazam

    async def run():
        return await Shazam().recognize(path)

    out = asyncio.run(run())
    track = out.get("track") if isinstance(out, dict) else None
    if not track:
        return None
    album = year = ""
    for sec in track.get("sections") or []:
        for m in sec.get("metadata") or []:
            if m.get("title") == "Album":
                album = m.get("text", "")
            elif m.get("title") == "Released":
                year = m.get("text", "")
    return {"title": track.get("title"), "artist": track.get("subtitle"), "album": album, "year": year,
            "cover": (track.get("images") or {}).get("coverarthq") or (track.get("images") or {}).get("coverart"),
            "link": track.get("url")}


def acoustid_match(path):
    if not settings.acoustid_api_key:
        return None
    import acoustid
    for score, rid, title, artist in acoustid.match(settings.acoustid_api_key, path):
        if score > 0.5 and title:
            return {"title": title, "artist": artist or "", "album": "", "score": round(score, 2),
                    "link": f"https://musicbrainz.org/recording/{rid}"}
    return None


def audd(path):
    if not settings.audd_api_token:
        return None
    with open(path, "rb") as fh:
        r = httpx.post("https://api.audd.io/", data={"api_token": settings.audd_api_token, "return": "spotify"},
                       files={"file": fh}, timeout=40)
    res = (r.json() or {}).get("result")
    if not res:
        return None
    return {"title": res.get("title"), "artist": res.get("artist"), "album": res.get("album"),
            "year": (res.get("release_date") or "")[:4], "link": res.get("song_link")}


ENGINES = [
    ("ShazamIO", shazam, lambda: True),
    ("AcoustID", acoustid_match, lambda: bool(settings.acoustid_api_key)),
    ("AudD", audd, lambda: bool(settings.audd_api_token)),
]


def recognize_bytes(data, suffix=".m4a", engines=None):
    engines = engines or ENGINES
    tried = []
    with tempfile.TemporaryDirectory() as d:
        src = os.path.join(d, "clip" + suffix)
        with open(src, "wb") as fh:
            fh.write(data)
        try:
            wav = to_wav(src)
        except Exception as e:
            log.warning("ffmpeg conversion failed, using the original file: %s", e)
            wav = src
        for name, fn, configured in engines:
            if not configured():
                tried.append(f"{name}: not configured")
                continue
            try:
                hit = fn(wav)
            except Exception as e:
                log.warning("%s failed: %s", name, e)
                tried.append(f"{name}: error")
                continue
            if hit and hit.get("title"):
                return dict(hit, engine=name, tried=tried + [f"{name}: match"])
            tried.append(f"{name}: no match")
    return {"engine": None, "tried": tried}
