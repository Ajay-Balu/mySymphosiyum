"""Global song catalog: YouTube Music (search, related/radio), Deezer, MusicBrainz, Last.fm.

YouTube Music results have the same shape as Song Drop's search results, so they can be
downloaded with one tap. The other sources add metadata and "similar" context.
"""
import logging
import re
import threading
from concurrent.futures import ThreadPoolExecutor

import httpx

from .config import settings

log = logging.getLogger("hub.catalog")


def norm(s):
    s = (s or "").lower()
    s = re.sub(r"\(.*?\)|\[.*?\]", " ", s)            # drop (From "X"), [Remix] ...
    s = re.sub(r"masstamilan\.\w+|tamilwire|isaimini|starmusiq", " ", s)
    return re.sub(r"[^a-z0-9]+", "", s)


def _thumb(item):
    t = item.get("thumbnails") or []
    return t[-1]["url"] if t else ""


def _artists(item):
    a = item.get("artists") or []
    return ", ".join(x.get("name", "") for x in a if x.get("name"))


def _duration(item):
    if item.get("duration"):
        return item["duration"]
    secs = item.get("duration_seconds") or item.get("lengthSeconds")
    if secs:
        secs = int(secs)
        return f"{secs // 60}:{secs % 60:02d}"
    if item.get("length"):
        return item["length"]
    return ""


def yt_song(r, music=True):
    alb = r.get("album") or {}
    return {"type": "song", "id": r["videoId"], "title": r.get("title", ""), "artist": _artists(r),
            "album": alb.get("name", "") if isinstance(alb, dict) else "",
            "album_id": alb.get("id") if isinstance(alb, dict) else None,
            "duration": _duration(r), "thumb": _thumb(r), "music": music}


class Catalog:
    def __init__(self, client=None, yt=None):
        self.http = client or httpx.Client(timeout=20, headers={"User-Agent": settings.user_agent})
        self._yt = yt
        self._yt_lock = threading.Lock()

    # ------------------------------------------------------------ YouTube Music
    def yt(self):
        with self._yt_lock:
            if self._yt is None:
                from ytmusicapi import YTMusic
                self._yt = YTMusic()
            return self._yt

    def yt_search(self, query, limit=10):
        res = self.yt().search(query, filter="songs", limit=limit)
        return [yt_song(r) for r in res if r.get("videoId")][:limit]

    def yt_related(self, video_id, limit=25):
        """YouTube Music's own 'radio' for a song - great for Tamil/Indian film music."""
        wp = self.yt().get_watch_playlist(videoId=video_id, limit=limit + 1, radio=True)
        out = []
        for t in wp.get("tracks") or []:
            if t.get("videoId") and t["videoId"] != video_id:
                out.append(yt_song(t))
        return out[:limit]

    def yt_best_match(self, title, artist):
        try:
            res = self.yt_search(f"{title} {artist}".strip(), limit=5)
        except Exception as e:
            log.info("YT search failed for %s - %s: %s", title, artist, e)
            return None
        if not res:
            return None
        nt, na = norm(title), norm((artist or "").split(",")[0])
        for r in res:
            if nt and nt in norm(r["title"]) and (not na or na in norm(r["artist"]) or na in norm(r["album"])):
                return r
        for r in res:
            if nt and (nt in norm(r["title"]) or norm(r["title"]) in nt):
                return r
        return res[0]

    # ------------------------------------------------------------ Deezer (no key)
    def deezer_track(self, title, artist):
        q = f'artist:"{artist}" track:"{title}"' if artist else title
        r = self.http.get("https://api.deezer.com/search", params={"q": q, "limit": 3})
        data = (r.json() or {}).get("data") or []
        if not data and artist:
            r = self.http.get("https://api.deezer.com/search", params={"q": f"{title} {artist}", "limit": 3})
            data = (r.json() or {}).get("data") or []
        return data[0] if data else None

    def deezer_similar(self, title, artist, limit=15):
        t = self.deezer_track(title, artist)
        if not t:
            return []
        aid = (t.get("artist") or {}).get("id")
        out = []
        rel = self.http.get(f"https://api.deezer.com/artist/{aid}/related", params={"limit": 6}).json().get("data") or []
        for a in rel:
            top = self.http.get(f"https://api.deezer.com/artist/{a['id']}/top", params={"limit": 3}).json().get("data") or []
            out += [{"title": s["title"], "artist": a["name"]} for s in top]
        return out[:limit]

    # ------------------------------------------------------------ Last.fm (optional key)
    def lastfm_similar(self, title, artist, limit=15):
        if not settings.lastfm_api_key or not artist:
            return []
        r = self.http.get("https://ws.audioscrobbler.com/2.0/", params={
            "method": "track.getsimilar", "track": title, "artist": artist, "limit": limit,
            "api_key": settings.lastfm_api_key, "format": "json", "autocorrect": 1})
        tracks = ((r.json() or {}).get("similartracks") or {}).get("track") or []
        return [{"title": t["name"], "artist": (t.get("artist") or {}).get("name", "")} for t in tracks]

    # ------------------------------------------------------------ MusicBrainz (+ Deezer) metadata
    def metadata_candidates(self, title, artist, album=""):
        out = []
        try:
            q = f'recording:"{title}"' + (f' AND artist:"{artist}"' if artist else "")
            r = self.http.get("https://musicbrainz.org/ws/2/recording/", params={"query": q, "fmt": "json", "limit": 3})
            for rec in (r.json() or {}).get("recordings", [])[:3]:
                rel = (rec.get("releases") or [{}])[0]
                out.append({"source": "musicbrainz", "title": rec.get("title"),
                            "artist": "".join(a.get("name", "") + a.get("joinphrase", "") for a in rec.get("artist-credit", [])),
                            "album": rel.get("title"), "date": rel.get("date") or rec.get("first-release-date"),
                            "score": rec.get("score")})
        except Exception as e:
            log.info("MusicBrainz lookup failed: %s", e)
        try:
            t = self.deezer_track(title, artist)
            if t:
                out.append({"source": "deezer", "title": t.get("title"), "artist": (t.get("artist") or {}).get("name"),
                            "album": (t.get("album") or {}).get("title"),
                            "cover": (t.get("album") or {}).get("cover_xl")})
        except Exception as e:
            log.info("Deezer lookup failed: %s", e)
        try:
            yt = self.yt_best_match(title, artist)
            if yt:
                out.append({"source": "youtube_music", "title": yt["title"], "artist": yt["artist"], "album": yt["album"]})
        except Exception:
            pass
        return out


# ---------------------------------------------------------------- resolving suggestions
def match_library(nd, title, artist, exclude=()):
    """Best Navidrome song for (title, artist), or None."""
    try:
        cands = nd.search_songs(f"{title}", count=20)
        if artist and len(cands) < 3:
            cands += nd.search_songs(f"{title} {artist.split(',')[0]}", count=10)
    except Exception as e:
        log.info("Navidrome search failed: %s", e)
        return None
    nt, na = norm(title), norm((artist or "").split(",")[0])
    best, best_score = None, 0
    for s in cands:
        if s.get("id") in exclude:
            continue
        st = norm(s.get("title"))
        if not st or not nt:
            continue
        score = 0
        if st == nt:
            score = 3
        elif nt in st or st in nt:
            score = 2
        if score and na:
            hay = norm(s.get("artist")) + norm(s.get("albumArtist")) + norm(s.get("album"))
            score += 2 if na in hay else 0
        if score > best_score:
            best, best_score = s, score
    return best if best_score >= 3 or (best_score >= 2 and not artist) else None


def lib_song(s):
    return {"id": s["id"], "title": s.get("title"), "artist": s.get("artist"), "album": s.get("album"),
            "album_id": s.get("albumId"), "duration": s.get("duration"), "cover_art": s.get("coverArt")}


def resolve(suggestions, nd, catalog, annotate, want_catalog=True, exclude_ids=(), max_workers=6):
    """Split suggestions into songs already in Navidrome and downloadable YouTube Music songs."""
    seen_lib, seen_yt = set(exclude_ids), set()
    sugg = []
    for s in suggestions:
        t, a = (s.get("title") or "").strip(), (s.get("artist") or "").strip()
        if t and (norm(t), norm(a)) not in {(norm(x["title"]), norm(x["artist"])) for x in sugg}:
            sugg.append({"title": t, "artist": a, "reason": s.get("reason")})

    def work(s):
        lib = match_library(nd, s["title"], s["artist"]) if nd is not None else None
        if lib:
            return ("lib", s, lib)
        if want_catalog:
            yt = catalog.yt_best_match(s["title"], s["artist"])
            if yt:
                return ("yt", s, yt)
        return ("none", s, None)

    library, online, missing = [], [], []
    with ThreadPoolExecutor(max_workers=max_workers) as ex:
        for kind, s, hit in ex.map(work, sugg):
            if kind == "lib" and hit["id"] not in seen_lib:
                seen_lib.add(hit["id"])
                library.append(dict(lib_song(hit), reason=s.get("reason")))
            elif kind == "yt" and hit["id"] not in seen_yt:
                seen_yt.add(hit["id"])
                online.append(dict(hit, reason=s.get("reason")))
            elif kind == "none":
                missing.append(s)
    return {"library": library, "catalog": annotate(online) if online else [], "not_found": missing}
