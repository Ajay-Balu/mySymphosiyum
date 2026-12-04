"""Home-page charts: JioSaavn + YouTube Music top lists, matched against the Navidrome library.

Raw chart lists are fetched every few hours in a background thread; library matches are
refreshed more often (downloads land in Navidrome all the time). A request never waits for the
network once the first build is done.

JioSaavn is an unofficial (web) API and can change without notice: every JioSaavn chart has a
YouTube Music fallback, and a chart that fails keeps its last good copy.
"""
import html
import logging
import re
import threading
import time
from concurrent.futures import ThreadPoolExecutor

import httpx

from .catalog import lib_song, match_library, norm
from .config import settings

log = logging.getLogger("hub.charts")

SAAVN_API = "https://www.jiosaavn.com/api.php"
SAAVN_BASE = {"api_version": "4", "_format": "json", "_marker": "0", "ctx": "web6dot0"}

# (id, title, subtitle, primary source, fallback source)
#   ("saavn", chart title prefix, language cookie, known token)
#   ("yt", chart title in get_charts(country=IN), known playlist id)
SHELVES = [
    ("tamil_top50", "Tamil Top 50", "This week · JioSaavn",
     ("saavn", "Tamil: India Superhits Top 50", "tamil", "Dq3pWn1coqesud-ETNX4vg__"),
     ("yt", "Top Weekly Videos Tamil", "PL4fGSI1pDJn4WX22qg1Po7qKOwOb4H6Sk")),
    ("india_weekly", "Top India this week", "Top 100 · YouTube Music",
     ("yt", "Top 100 Music Videos India", "PL4fGSI1pDJn40WjZ6utkIuj2rNg-7iGsq"),
     ("saavn", "India Superhits Top 50", "english", "VuJUPQ9ch77bB,U5Yp5iAA__")),
    ("international_top50", "International Top 50", "This week · JioSaavn",
     ("saavn", "International : India Superhits Top 50", "english", "aXoCADwITrUCObrEMJSxEw__"),
     ("yt", "Top Weekly Videos International", "PL4fGSI1pDJn49TUu37nJoN2QTeYuRwmNv")),
    ("trending_today", "Trending today", "India · YouTube Music",
     ("yt", "Trending 20 India", None),
     ("saavn", "Trending Today", "hindi", "I3kvhipIy73uCJW60TJk1Q__")),
    ("your_top_week", "Your top this week", "From your listening history", ("history",), None),
    ("most_searched_tamil", "Most searched Tamil", "JioSaavn",
     ("saavn", "Most Searched Songs - Tamil", "tamil", "TSfQp8AhNQel7JpGxdAPvw__"), None),
    ("tamil_today", "Today's Tamil Top 50", "Updated daily · JioSaavn",
     ("saavn", "Trending Today", "tamil", "I3kvhipIy73uCJW60TJk1Q__"),
     ("yt", "Top Weekly Videos Tamil", "PL4fGSI1pDJn4WX22qg1Po7qKOwOb4H6Sk")),
]

CHART_TTL = 3 * 3600          # refetch chart lists
MATCH_TTL = 20 * 60           # recheck library matches
MAX_ITEMS = 50


def search_title(title):
    """Chart titles carry extras the library doesn't: (From "Film"), (Official Video), | Punjabi Song 2026 ..."""
    t = re.sub(r"\(.*?\)|\[.*?\]", " ", title or "")
    t = re.split(r"\s[|]\s|\s-\s(?:from|official|lyric|full|video|audio)\b", t, flags=re.I)[0]
    t = re.sub(r"\b(official|lyrical?|video|audio|song|full)\b.*$", "", t, flags=re.I)
    return re.sub(r"\s+", " ", t).strip() or (title or "").strip()


def key_of(title, artist):
    return norm(title) + "|" + norm((artist or "").split(",")[0])


def _clean(s):
    return html.unescape(s or "").strip()


def display_title(title, album=""):
    """'Veezha Veera (From "O.M: Operation Mole")' -> ('Veezha Veera', 'O.M: Operation Mole').
    YouTube video titles lose '(Official Audio)', '| Punjabi Song 2026' and similar noise."""
    t = _clean(title)
    m = re.search(r'\s*\(From\s+["“]?(.+?)["”]?\)\s*$', t, flags=re.I)
    if m:
        film = m.group(1).strip()
        t = t[:m.start()].strip()
        if not album or norm(album) == norm(title) or norm(album) == norm(t) or norm(film) in norm(album):
            album = film
    t = re.sub(r"\s*[(\[](official|lyric(al)?|full)?\s*(music\s+)?(video|audio|song|lyrics?)[^)\]]*[)\]]", "", t, flags=re.I)
    t = re.split(r"\s[|]\s", t)[0].strip()
    return t or _clean(title), album


def _mmss(secs):
    try:
        secs = int(secs)
    except (TypeError, ValueError):
        return ""
    return f"{secs // 60}:{secs % 60:02d}" if secs > 0 else ""


class ChartSources:
    """Raw chart fetchers. Each returns a list of {title, artist, album, duration, thumb, video_id}."""

    def __init__(self, client=None, yt=None):
        self.http = client or httpx.Client(timeout=25, follow_redirects=True,
                                           headers={"User-Agent": settings.user_agent})
        self._yt = yt
        self._yt_charts = None
        self._yt_charts_at = 0

    # ------------------------------------------------------------ JioSaavn
    def _saavn(self, params, lang):
        r = self.http.get(SAAVN_API, params=dict(SAAVN_BASE, **params), cookies={"L": lang})
        r.raise_for_status()
        return r.json()

    def saavn_token(self, title, lang, known):
        """Charts are listed per language; look the token up by title, fall back to the known one."""
        try:
            for c in self._saavn({"__call": "content.getCharts"}, lang) or []:
                if _clean(c.get("title")).lower() == title.lower():
                    tok = (c.get("perma_url") or "").rstrip("/").split("/")[-1]
                    if tok:
                        return tok
        except Exception as e:
            log.info("JioSaavn chart list failed (%s): %s", lang, e)
        return known

    def saavn_chart(self, title, lang, known):
        tok = self.saavn_token(title, lang, known)
        d = self._saavn({"__call": "webapi.get", "token": tok, "type": "playlist", "p": "1",
                         "n": str(MAX_ITEMS), "includeMetaTags": "0"}, lang)
        out = []
        for s in (d or {}).get("list") or []:
            if s.get("type") not in (None, "song"):
                continue
            mi = s.get("more_info") or {}
            artists = [a.get("name") for a in ((mi.get("artistMap") or {}).get("primary_artists") or []) if a.get("name")]
            artist = ", ".join(artists) or _clean((s.get("subtitle") or "").split(" - ")[0])
            title, album = display_title(s.get("title"), _clean(mi.get("album")))
            out.append({"title": title, "artist": _clean(artist), "album": album,
                        "duration": _mmss(mi.get("duration")),
                        "thumb": (s.get("image") or "").replace("150x150", "500x500"), "video_id": None})
        return out

    # ------------------------------------------------------------ YouTube Music
    def yt(self):
        if self._yt is None:
            from ytmusicapi import YTMusic
            self._yt = YTMusic(language="en", location="IN")
        return self._yt

    def yt_playlist_id(self, title, known):
        if not self._yt_charts or time.time() - self._yt_charts_at > CHART_TTL:
            try:
                self._yt_charts = self.yt().get_charts(country="IN")
                self._yt_charts_at = time.time()
            except Exception as e:
                log.info("YouTube Music charts failed: %s", e)
        for group in ("videos", "languages", "genres"):
            for p in (self._yt_charts or {}).get(group) or []:
                if (p.get("title") or "").lower() == title.lower() and p.get("playlistId"):
                    return p["playlistId"]
        return known

    def yt_chart(self, title, known):
        pid = self.yt_playlist_id(title, known)
        if not pid:
            raise RuntimeError(f"YouTube Music chart '{title}' not found")
        pl = self.yt().get_playlist(pid, limit=MAX_ITEMS)
        out = []
        for t in pl.get("tracks") or []:
            if not t.get("videoId"):
                continue
            alb = t.get("album") or {}
            thumbs = t.get("thumbnails") or []
            title, _ = display_title(t.get("title"))
            out.append({"title": title,
                        "artist": ", ".join(a.get("name", "") for a in t.get("artists") or [] if a.get("name")),
                        "album": alb.get("name", "") if isinstance(alb, dict) else "",
                        "duration": t.get("duration") or _mmss(t.get("duration_seconds")),
                        "thumb": thumbs[-1]["url"] if thumbs else "", "video_id": t["videoId"]})
        return out[:MAX_ITEMS]

    def fetch(self, spec):
        kind = spec[0]
        if kind == "saavn":
            return self.saavn_chart(spec[1], spec[2], spec[3]), "JioSaavn"
        if kind == "yt":
            return self.yt_chart(spec[1], spec[2]), "YouTube Music"
        raise ValueError(kind)


class Charts:
    """Keeps the home shelves fresh and answers /api/home quickly."""

    def __init__(self, db, nd, tracker, catalog, sources=None):
        self.db, self.nd, self.tracker, self.catalog = db, nd, tracker, catalog
        self.src = sources or ChartSources()
        self.lock = threading.RLock()
        self.raw = {}                 # shelf id -> {"items": [...], "source": str, "at": epoch}
        self.matches = {}             # key -> (nd song dict | None, checked_at)
        self.built_at = 0
        self._stop = threading.Event()
        self._thread = None
        db.x("CREATE TABLE IF NOT EXISTS chart_videos (k TEXT PRIMARY KEY, video_id TEXT, updated_at INTEGER)")

    # ------------------------------------------------------------ refresh
    def refresh_charts(self, force=False):
        for sid, _title, _sub, primary, fallback in SHELVES:
            if primary[0] == "history":
                continue
            cur = self.raw.get(sid)
            if cur and not force and time.time() - cur["at"] < CHART_TTL:
                continue
            items, source = None, None
            for spec in (primary, fallback):
                if not spec:
                    continue
                try:
                    items, source = self.src.fetch(spec)
                    if items:
                        break
                except Exception as e:
                    log.warning("chart %s from %s failed: %s", sid, spec[0], e)
            if items:
                with self.lock:
                    self.raw[sid] = {"items": items, "source": source, "at": time.time()}
            elif cur:
                log.info("chart %s: keeping the copy from %s", sid, time.ctime(cur["at"]))

    def refresh_matches(self, force=False):
        todo = {}
        now = time.time()
        with self.lock:
            for shelf in self.raw.values():
                for it in shelf["items"]:
                    k = key_of(it["title"], it["artist"])
                    m = self.matches.get(k)
                    if force or not m or now - m[1] > MATCH_TTL:
                        todo[k] = it
        if not todo:
            return

        def work(item):
            try:
                return match_library(self.nd, search_title(item["title"]), item["artist"])
            except Exception:
                return None

        with ThreadPoolExecutor(max_workers=8) as ex:
            for k, hit in zip(todo, ex.map(work, todo.values())):
                self.matches[k] = (hit, now)

    def build(self, force=False):
        self.refresh_charts(force)
        self.refresh_matches(force)
        self.built_at = time.time()

    def run_forever(self):
        if self._thread:
            return

        def loop():
            while not self._stop.is_set():
                try:
                    self.build()
                except Exception as e:
                    log.warning("chart refresh failed: %s", e)
                self._stop.wait(MATCH_TTL)

        self._thread = threading.Thread(target=loop, name="charts", daemon=True)
        self._thread.start()

    def stop(self):
        self._stop.set()

    # ------------------------------------------------------------ read side
    def _video_map(self, keys):
        if not keys:
            return {}
        marks = ",".join("?" * len(keys))
        rows = self.db.q(f"SELECT k, video_id FROM chart_videos WHERE k IN ({marks})", list(keys))
        return {r["k"]: r["video_id"] for r in rows}

    def _decorate(self, items, archive_ids):
        keys = [key_of(i["title"], i["artist"]) for i in items]
        vids = self._video_map(keys)
        all_vids = [i.get("video_id") or vids.get(k) for i, k in zip(items, keys)]
        rows = self.tracker.latest_by_video([v for v in all_vids if v])
        out = []
        for rank, (it, k, vid) in enumerate(zip(items, keys, all_vids), start=1):
            x = {"rank": rank, "key": k, "title": it["title"], "artist": it["artist"], "album": it.get("album", ""),
                 "duration": it.get("duration", ""), "thumb": it.get("thumb", ""), "video_id": vid,
                 "state": "new", "nd_song_id": None, "cover_art": None, "download_id": None}
            hit = (self.matches.get(k) or (None, 0))[0]
            r = rows.get(vid) if vid else None
            if r and r["status"] in ("cancelled", "deleted"):
                r = None                    # stopped or deleted: offer the download again
            if hit:
                x.update(state="library", nd_song_id=hit["id"], cover_art=hit.get("coverArt"))
            elif r:
                x.update(state=r["status"], download_id=r["id"], nd_song_id=r.get("nd_song_id"))
            elif vid and vid in archive_ids:
                x["state"] = "in_library"
            out.append(x)
        return out

    def _history_shelf(self, history_top):
        out = []
        for rank, s in enumerate(history_top(self.db, "songs", 7, MAX_ITEMS), start=1):
            out.append({"rank": rank, "key": "nd:" + s["id"], "title": s.get("title") or "", "artist": s.get("artist") or "",
                        "album": s.get("album") or "", "duration": "", "thumb": "", "video_id": None,
                        "state": "library", "nd_song_id": s["id"], "cover_art": s.get("cover_art"),
                        "download_id": None, "plays": s.get("plays")})
        return out

    def home(self, history_top, archive_ids, limit=None):
        if not self.built_at:
            self.build()
        shelves = []
        for sid, title, sub, primary, _fb in SHELVES:
            if primary[0] == "history":
                items = self._history_shelf(history_top)
                source = "history"
            else:
                raw = self.raw.get(sid)
                if not raw:
                    continue
                items = self._decorate(raw["items"], archive_ids)
                source = raw["source"]
                if source != ("JioSaavn" if primary[0] == "saavn" else "YouTube Music"):
                    sub = f"{sub.split(' · ')[0]} · {source}"
            if not items:
                continue
            in_lib = sum(1 for i in items if i["state"] == "library" or (i["state"] == "available" and i["nd_song_id"]))
            shelves.append({"id": sid, "title": title, "subtitle": sub, "source": source,
                            "in_library": in_lib, "total": len(items),
                            "items": items[:limit] if limit else items})
        return {"updated_at": int(self.built_at * 1000), "shelves": shelves}

    def shelf(self, sid, history_top, archive_ids):
        for s in self.home(history_top, archive_ids)["shelves"]:
            if s["id"] == sid:
                return s
        return None

    def forget_songs(self, song_ids):
        """Songs moved to the recycle bin are no longer 'in your library'."""
        ids = set(song_ids)
        for k, (hit, at) in list(self.matches.items()):
            if hit and hit.get("id") in ids:
                self.matches.pop(k, None)

    # ------------------------------------------------------------ downloads
    def download(self, item):
        """Find the song on YouTube Music (the audio-only 'song' version when there is one) and hand it to
        Song Drop. The chosen video is remembered so the chart shows the download's progress."""
        k = key_of(item["title"], item.get("artist") or "")
        hit = self.catalog.yt_best_match(search_title(item["title"]), item.get("artist") or "")
        if not hit and item.get("video_id"):
            hit = {"id": item["video_id"], "title": item["title"], "artist": item.get("artist") or "",
                   "album": item.get("album") or "", "album_id": None, "thumb": item.get("thumb") or "", "music": True}
        if not hit:
            raise LookupError("Couldn't find this song on YouTube Music")
        hit = dict(hit, thumb=hit.get("thumb") or item.get("thumb") or "")
        self.db.x("INSERT OR REPLACE INTO chart_videos(k, video_id, updated_at) VALUES(?,?,?)",
                  (k, hit["id"], int(time.time() * 1000)))
        self.matches.pop(k, None)
        return self.tracker.start(hit)
