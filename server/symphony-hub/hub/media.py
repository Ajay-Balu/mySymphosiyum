"""Library files: read/write tags, fetch + embed lyrics (LRCLIB), duplicates, taste profile."""
import json
import logging
import os
import re
import time
from collections import Counter, defaultdict

import httpx

from .catalog import norm
from .config import settings
from .db import now_ms

log = logging.getLogger("hub.media")

EDITABLE = ["title", "artist", "album", "albumartist", "date", "genre", "tracknumber", "discnumber"]


class MediaError(RuntimeError):
    pass


def song_file(nd, song_id):
    """(navidrome song dict, absolute path) for a Navidrome song id."""
    song = nd.get_song(song_id)
    if not song:
        raise MediaError("song not found in Navidrome")
    path = resolve_path(song.get("path"))
    if path is None and hasattr(nd, "ensure_real_paths"):
        # Navidrome reported a made-up "Artist/Album/Title" path: switch real paths on and ask again
        try:
            if nd.ensure_real_paths():
                song = nd.get_song(song_id) or song
                path = resolve_path(song.get("path"))
        except Exception as e:
            log.warning("could not enable real paths in Navidrome: %s", e)
    if path is None:
        raise MediaError(f"file not found on the server: {song.get('path')}")
    return song, path


def resolve_path(p):
    """Map a path reported by Navidrome to a file the hub can open."""
    if not p:
        return None
    cands = []
    if os.path.isabs(p):
        cands.append(p)
        if p.startswith(settings.navidrome_music_root + "/"):
            cands.append(os.path.join(settings.music_dir, p[len(settings.navidrome_music_root) + 1:]))
    cands.append(os.path.join(settings.music_dir, p.lstrip("/")))
    for c in cands:
        if os.path.isfile(c):
            return c
    return None


# ---------------------------------------------------------------- tags
def read_tags(path):
    import mutagen
    f = mutagen.File(path, easy=True)
    if f is None:
        raise MediaError("unsupported file type")
    tags = {k: (f.tags.get(k) or [""])[0] if f.tags else "" for k in EDITABLE}
    info = getattr(f, "info", None)
    tags["_format"] = type(f).__name__
    tags["_duration"] = round(getattr(info, "length", 0) or 0)
    tags["_has_lyrics"] = has_lyrics(path)
    return tags


def write_tags(path, changes, journal_dir=None):
    import mutagen
    f = mutagen.File(path, easy=True)
    if f is None:
        raise MediaError("unsupported file type")
    if f.tags is None:
        f.add_tags()
    before = {k: (f.tags.get(k) or [""])[0] for k in EDITABLE}
    applied = {}
    for k, v in changes.items():
        if k not in EDITABLE or v is None:
            continue
        v = str(v).strip()
        if v == before.get(k, ""):
            continue
        if v:
            f.tags[k] = [v]
        elif k in f.tags:
            del f.tags[k]
        applied[k] = v
    if applied:
        f.save()
        if journal_dir:
            with open(os.path.join(journal_dir, "tag-history.jsonl"), "a", encoding="utf-8") as j:
                j.write(json.dumps({"at": now_ms(), "path": path, "before": before, "after": applied},
                                   ensure_ascii=False) + "\n")
    return applied


# ---------------------------------------------------------------- lyrics
def has_lyrics(path):
    if os.path.exists(os.path.splitext(path)[0] + ".lrc"):
        return True
    try:
        import mutagen
        f = mutagen.File(path)
        if f is None or f.tags is None:
            return False
        keys = [str(k) for k in f.tags.keys()]
        return any(k == "\xa9lyr" or k.startswith("USLT") or k.lower() == "lyrics" for k in keys)
    except Exception:
        return False


def lrclib_lookup(http, title, artist, album, duration):
    params = {"track_name": title, "artist_name": artist}
    if album:
        params["album_name"] = album
    if duration:
        params["duration"] = int(duration)
    try:
        r = http.get("https://lrclib.net/api/get", params=params)
        if r.status_code == 200:
            d = r.json()
            if d.get("syncedLyrics") or d.get("plainLyrics"):
                return d
    except Exception as e:
        log.info("lrclib get failed: %s", e)
    # Fuzzy search; prefer synced lyrics with a close duration
    q = f"{title} {artist}".strip()
    r = http.get("https://lrclib.net/api/search", params={"q": q})
    results = r.json() if r.status_code == 200 else []
    if not results:
        r = http.get("https://lrclib.net/api/search", params={"track_name": title})
        results = r.json() if r.status_code == 200 else []
    nt = norm(title)
    best, best_score = None, -1
    for d in results or []:
        if not (d.get("syncedLyrics") or d.get("plainLyrics")):
            continue
        score = 0
        if norm(d.get("trackName")) == nt:
            score += 3
        elif nt and nt in norm(d.get("trackName")):
            score += 1
        if artist and norm(artist.split(",")[0]) in norm(d.get("artistName")):
            score += 2
        if d.get("syncedLyrics"):
            score += 1
        if duration and d.get("duration") and abs(float(d["duration"]) - float(duration)) <= 3:
            score += 2
        if score > best_score:
            best, best_score = d, score
    return best if best_score >= 3 else None


def clean_title(t):
    return re.sub(r"\s*[-–]\s*masstamilan\.\w+|\(masstamilan\.\w+\)|\[masstamilan\.\w+\]", "", t or "",
                  flags=re.I).strip()


def embed_lyrics(path, text):
    import mutagen
    from mutagen.id3 import ID3, USLT
    from mutagen.mp4 import MP4
    f = mutagen.File(path)
    if f is None:
        raise MediaError("unsupported file type")
    if isinstance(f, MP4):
        if f.tags is None:
            f.add_tags()
        f.tags["\xa9lyr"] = [text]
        f.save()
    elif path.lower().endswith(".mp3"):
        try:
            id3 = ID3(path)
        except Exception:
            id3 = ID3()
        id3.delall("USLT")
        id3.add(USLT(encoding=3, lang="eng", desc="", text=text))
        id3.save(path)
    else:
        if f.tags is None:
            f.add_tags()
        f.tags["LYRICS"] = text
        f.save()


def fetch_lyrics(nd, song_id, http=None, save=True):
    http = http or httpx.Client(timeout=20, headers={"User-Agent": settings.user_agent})
    song, path = song_file(nd, song_id)
    title = clean_title(song.get("title"))
    artist = clean_title((song.get("artist") or "").split(",")[0].split("&")[0])
    album = clean_title(song.get("album"))
    d = lrclib_lookup(http, title, artist, album, song.get("duration"))
    if not d:
        raise MediaError("No lyrics found on LRCLIB for this song")
    synced = d.get("syncedLyrics")
    if synced and not re.search(r"^\[\d{1,2}:\d{2}", synced, flags=re.M):
        synced = None  # some LRCLIB entries call plain text "synced"
    text = synced or d.get("plainLyrics") or d.get("syncedLyrics")
    result = {"synced": bool(synced), "lyrics": text, "source": "LRCLIB",
              "matched": f"{d.get('trackName')} - {d.get('artistName')}"}
    if save:
        with open(os.path.splitext(path)[0] + ".lrc", "w", encoding="utf-8") as fh:
            fh.write(text)
        try:
            embed_lyrics(path, text)
            result["embedded"] = True
        except Exception as e:
            log.warning("embedding lyrics failed for %s: %s", path, e)
            result["embedded"] = False
        nd.start_scan_safe()
    return result


# ---------------------------------------------------------------- duplicates
def find_duplicates(nd, max_songs=20000):
    songs, offset = [], 0
    while offset < max_songs:
        batch = nd.search_songs("", count=500, offset=offset)
        if not batch:
            break
        songs += batch
        offset += len(batch)
        if len(batch) < 500:
            break
    groups = defaultdict(list)
    for s in songs:
        key = (norm(clean_title(s.get("title"))), norm((s.get("artist") or "").split(",")[0]))
        if key[0]:
            groups[key].append(s)
    out = []
    for (_, _), items in groups.items():
        if len(items) < 2:
            continue
        # same song if durations are within 4 s of each other
        items.sort(key=lambda s: s.get("duration") or 0)
        cluster = [items[0]]
        for s in items[1:]:
            if abs((s.get("duration") or 0) - (cluster[-1].get("duration") or 0)) <= 4:
                cluster.append(s)
        if len(cluster) > 1:
            out.append([{"id": s["id"], "title": s.get("title"), "artist": s.get("artist"), "album": s.get("album"),
                         "path": s.get("path"), "duration": s.get("duration"), "bitRate": s.get("bitRate"),
                         "suffix": s.get("suffix"), "cover_art": s.get("coverArt")} for s in cluster])
    out.sort(key=lambda g: g[0]["title"] or "")
    return {"scanned": len(songs), "groups": out}


# ---------------------------------------------------------------- taste profile
def taste_profile(db, days=180):
    since = now_ms() - days * 86_400_000
    rows = db.q("SELECT p.song_id, p.counted, p.skipped, s.title, s.artist FROM plays p "
                "LEFT JOIN songs s ON s.id=p.song_id WHERE p.ended_at>=?", (since,))
    artists, songs, skips, meta = Counter(), Counter(), Counter(), {}
    for r in rows:
        meta[r["song_id"]] = r
        if r["counted"]:
            songs[r["song_id"]] += 1
            for a in (r["artist"] or "").split(","):
                if a.strip():
                    artists[a.strip()] += 1
        if r["skipped"]:
            skips[r["song_id"]] += 1
    return {
        "plays": sum(songs.values()), "skips": sum(skips.values()),
        "top_artists": [{"artist": a, "plays": n} for a, n in artists.most_common(15)],
        "top_songs": [{"title": meta[i]["title"], "artist": meta[i]["artist"], "plays": n} for i, n in songs.most_common(15)],
        "skipped_often": [{"title": meta[i]["title"], "artist": meta[i]["artist"], "skips": n}
                          for i, n in skips.most_common(8) if n >= 2],
    }


def library_sample(nd, db, size=100):
    """Songs to show the AI as 'in your library': most played + random."""
    out, seen = [], set()
    for r in db.q("SELECT s.id, s.title, s.artist FROM plays p JOIN songs s ON s.id=p.song_id "
                  "GROUP BY s.id ORDER BY SUM(p.counted) DESC LIMIT 40"):
        if r["id"] not in seen:
            seen.add(r["id"])
            out.append(r)
    try:
        for s in nd.random_songs(size):
            if s["id"] not in seen:
                seen.add(s["id"])
                out.append({"id": s["id"], "title": clean_title(s.get("title")), "artist": s.get("artist")})
    except Exception as e:
        log.info("random songs failed: %s", e)
    return out[:size + 40]


def wait(seconds):
    time.sleep(seconds)
