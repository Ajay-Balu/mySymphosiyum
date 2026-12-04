"""Symphony Hub - companion service for the mySymphosiyum Android player.

Song Drop bridge (catalog search + download tracking into Navidrome), listening history,
playlist/album sessions and stats, global catalog, on-demand AI, lyrics, tag editing,
song recognition and library tools.
"""
import hmac
import logging
import os
from contextlib import asynccontextmanager
from typing import Optional

from fastapi import Depends, FastAPI, File, Header, HTTPException, Query, UploadFile
from pydantic import BaseModel, Field

from . import ai as ai_mod
from . import history, media, recognize
from .ai import AIGateway, AIUnavailable
from .catalog import Catalog, lib_song, resolve
from .charts import Charts
from .trash import Trash, TrashError
from .clients import Navidrome, SongDrop
from .config import settings
from .db import DB
from .downloads import DownloadTracker, annotate_results, read_archive

VERSION = "0.3.0"
log = logging.getLogger("hub")


# ------------------------------------------------------------------ models
class SongIn(BaseModel):
    id: str
    title: Optional[str] = None
    artist: Optional[str] = None
    album: Optional[str] = None
    album_id: Optional[str] = None
    duration_ms: Optional[int] = None
    cover_art: Optional[str] = None


class PlayEvent(BaseModel):
    song: SongIn
    played_ms: int = Field(ge=0)
    end_reason: Optional[str] = None          # completed | skipped | stopped
    source_type: Optional[str] = None         # playlist | album | artist | queue | search | ai | radio | favorites
    source_id: Optional[str] = None
    source_name: Optional[str] = None
    track_count: Optional[int] = None
    ended_at: Optional[int] = None            # epoch ms; set when the app sends events late (offline)


class PlayBatch(BaseModel):
    events: list[PlayEvent]


class SeedSong(BaseModel):
    id: Optional[str] = None                  # Navidrome id (preferred)
    title: Optional[str] = None
    artist: Optional[str] = None


class SimilarIn(BaseModel):
    seeds: list[SeedSong] = []
    playlist_id: Optional[str] = None         # "add similar to this playlist"
    album_id: Optional[str] = None
    count: int = 20
    include_catalog: bool = True


class PromptIn(BaseModel):
    prompt: str
    count: int = 25


class RadioIn(BaseModel):
    recent: list[SeedSong] = []
    exclude_ids: list[str] = []
    count: int = 8


class PlaylistIn(BaseModel):
    name: str
    song_ids: list[str]


class SongIdsIn(BaseModel):
    song_ids: list[str]


class TagsIn(BaseModel):
    title: Optional[str] = None
    artist: Optional[str] = None
    album: Optional[str] = None
    albumartist: Optional[str] = None
    date: Optional[str] = None
    genre: Optional[str] = None
    tracknumber: Optional[str] = None
    discnumber: Optional[str] = None


class DownloadIn(BaseModel):
    id: str                                   # YouTube video id (from /api/catalog/search)
    title: str = ""
    artist: str = ""
    album: str = ""
    album_id: Optional[str] = None
    thumb: str = ""
    music: bool = True


# ------------------------------------------------------------------ app
class ChartDownloadIn(BaseModel):
    title: str
    artist: str = ""
    album: str = ""
    thumb: str = ""
    video_id: Optional[str] = None


def create_app(db=None, songdrop=None, navidrome=None, start_tracker=True, token=None, ai=None, catalog=None,
               chart_sources=None):
    state = {}
    expected = settings.token if token is None else token

    @asynccontextmanager
    async def lifespan(app):
        state["db"] = db or DB(settings.db_path)
        state["sd"] = songdrop or SongDrop()
        state["nd"] = navidrome or Navidrome()
        state["tracker"] = DownloadTracker(state["db"], state["sd"], state["nd"])
        state["ai"] = ai or AIGateway()
        state["cat"] = catalog or Catalog()
        state["charts"] = Charts(state["db"], state["nd"], state["tracker"], state["cat"], chart_sources)
        state["trash"] = Trash(state["db"], state["nd"], state["tracker"], state["sd"], state["charts"])
        if start_tracker:
            state["tracker"].run_forever()
            state["charts"].run_forever()
            state["trash"].run_forever()
        yield
        state["tracker"].stop()
        state["charts"].stop()
        state["trash"].stop()

    app = FastAPI(title="Symphony Hub", version=VERSION, lifespan=lifespan)

    def auth(x_hub_token: Optional[str] = Header(None), authorization: Optional[str] = Header(None)):
        if not expected:
            raise HTTPException(503, "HUB_TOKEN is not set on the server")
        given = x_hub_token or ""
        if not given and authorization and authorization.lower().startswith("bearer "):
            given = authorization[7:]
        if not hmac.compare_digest(given.encode(), expected.encode()):
            raise HTTPException(401, "bad or missing hub token")

    secured = [Depends(auth)]

    # -------------------------------------------------------------- status
    @app.get("/api/health")
    def health():
        return {"ok": True, "version": VERSION}

    @app.get("/api/status", dependencies=secured)
    def status():
        return {"version": VERSION, "songdrop": state["sd"].ping(),
                "navidrome": state["nd"].ping() if state["nd"].configured() else None,
                "ai": [f"{p['name']}: {', '.join(p['models'])}" for p in state["ai"].providers],
                "features": ["catalog", "home", "delete", "downloads", "history", "stats", "ai", "lyrics", "tags",
                             "recognize", "duplicates", "playlists"],
                "recognition": [n for n, _, ok in recognize.ENGINES if ok()]}

    # -------------------------------------------------------------- catalog / downloads
    @app.get("/api/catalog/search", dependencies=secured)
    def catalog_search(q: str = Query(..., min_length=1), type: str = "songs"):
        try:
            res = state["sd"].search(q, type)
        except Exception as e:
            raise HTTPException(502, f"Song Drop search failed: {e}")
        return annotate_results(res, state["tracker"], read_archive())

    @app.post("/api/downloads", dependencies=secured)
    def start_download(item: DownloadIn):
        try:
            return state["tracker"].start(item.model_dump())
        except Exception as e:
            raise HTTPException(502, f"Song Drop download failed: {e}")

    @app.get("/api/downloads", dependencies=secured)
    def list_downloads(active: bool = False, since: Optional[int] = None, limit: int = 100):
        return state["tracker"].list(active_only=active, since=since, limit=limit)

    @app.get("/api/downloads/{did}", dependencies=secured)
    def get_download(did: int):
        r = state["tracker"].row(did)
        if not r:
            raise HTTPException(404, "no such download")
        return r

    @app.post("/api/downloads/{did}/cancel", dependencies=secured)
    def cancel_download(did: int):
        """Stop a download - or take back one that already finished (accidental tap)."""
        row = state["tracker"].row(did)
        if not row:
            raise HTTPException(404, "no such download")
        if row["status"] == "available" and row["nd_song_id"]:
            res = state["trash"].delete([row["nd_song_id"]])      # restorable from the recycle bin
            if res["failed"]:
                raise HTTPException(409, res["failed"][0]["error"])
            return state["tracker"].row(did)
        if row["status"] == "available":
            try:
                state["sd"].cancel(row["job_id"])                 # Song Drop removes a file saved < 1 h ago
            except Exception as e:
                raise HTTPException(502, f"Song Drop: {e}")
            state["tracker"]._set(did, status="cancelled", progress="", error="")
            state["nd"].start_scan_safe()
            return state["tracker"].row(did)
        return state["tracker"].cancel(did)

    @app.post("/api/downloads/{did}/retry", dependencies=secured)
    def retry_download(did: int):
        r = state["tracker"].retry(did)
        if not r:
            raise HTTPException(404, "no such download")
        return r

    # -------------------------------------------------------------- history
    @app.post("/api/plays", dependencies=secured)
    def post_play(ev: PlayEvent):
        return history.record_play(state["db"], ev.model_dump())

    @app.post("/api/plays/batch", dependencies=secured)
    def post_plays(batch: PlayBatch):
        evs = sorted((e.model_dump() for e in batch.events), key=lambda e: e.get("ended_at") or 0)
        return [history.record_play(state["db"], e) for e in evs]

    @app.get("/api/history/songs", dependencies=secured)
    def song_history(limit: int = 50, before: Optional[int] = None, song_id: Optional[str] = None):
        return history.song_history(state["db"], limit, before, song_id)

    @app.get("/api/history/sessions", dependencies=secured)
    def session_history(source_type: Optional[str] = None, source_id: Optional[str] = None,
                        limit: int = 50, before: Optional[int] = None, counted_only: bool = False):
        return history.session_history(state["db"], source_type, source_id, limit, before, counted_only)

    @app.get("/api/stats/songs", dependencies=secured)
    def stats_songs(ids: str = Query(..., description="comma-separated Navidrome song ids")):
        return history.song_stats(state["db"], [i for i in ids.split(",") if i][:500])

    @app.get("/api/stats/sources", dependencies=secured)
    def stats_sources(source_type: str, ids: str):
        return history.source_stats(state["db"], source_type, [i for i in ids.split(",") if i][:500])

    @app.get("/api/stats/top", dependencies=secured)
    def stats_top(kind: str = "songs", days: int = 30, limit: int = 25):
        if kind not in ("songs", "playlists", "albums", "artists"):
            raise HTTPException(400, "kind must be songs, playlists, albums or artists")
        return history.top(state["db"], kind, days, min(limit, 200))

    # -------------------------------------------------------------- helpers
    def annotate(items):
        return annotate_results(items, state["tracker"], read_archive())

    def seeds_from(body):
        """Seed songs as {id,title,artist} from explicit seeds, a playlist or an album."""
        nd, seeds = state["nd"], []
        if body.playlist_id:
            songs, _ = nd.playlist_songs(body.playlist_id)
            seeds += [{"id": x["id"], "title": media.clean_title(x.get("title")), "artist": x.get("artist")} for x in songs]
        if body.album_id:
            songs, _ = nd.album_songs(body.album_id)
            seeds += [{"id": x["id"], "title": media.clean_title(x.get("title")), "artist": x.get("artist")} for x in songs]
        for sd in body.seeds:
            if sd.id and not (sd.title and sd.artist):
                try:
                    x = nd.get_song(sd.id) or {}
                    seeds.append({"id": sd.id, "title": media.clean_title(x.get("title")), "artist": x.get("artist")})
                    continue
                except Exception:
                    pass
            seeds.append({"id": sd.id, "title": sd.title, "artist": sd.artist})
        return [x for x in seeds if x.get("title")]

    def non_ai_similar(seeds, count):
        """YouTube Music radio + Last.fm + Deezer, used when AI is unavailable (and to enrich AI results)."""
        cat, out = state["cat"], []
        for seed in seeds[:2]:
            try:
                yt = cat.yt_best_match(seed["title"], seed.get("artist") or "")
                if yt:
                    out += [{"title": t["title"], "artist": t["artist"]} for t in cat.yt_related(yt["id"], count)]
            except Exception as e:
                log.info("YT related failed: %s", e)
            try:
                out += cat.lastfm_similar(seed["title"], seed.get("artist") or "", count)
            except Exception:
                pass
        if len(out) < count and seeds:
            try:
                out += cat.deezer_similar(seeds[0]["title"], seeds[0].get("artist") or "", count)
            except Exception as e:
                log.info("Deezer similar failed: %s", e)
        return out

    # -------------------------------------------------------------- catalog
    @app.get("/api/catalog/related", dependencies=secured)
    def catalog_related(video_id: Optional[str] = None, title: Optional[str] = None, artist: str = "", limit: int = 25):
        cat = state["cat"]
        if not video_id:
            if not title:
                raise HTTPException(400, "give video_id or title")
            m = cat.yt_best_match(title, artist)
            if not m:
                return []
            video_id = m["id"]
        return annotate(cat.yt_related(video_id, limit))

    @app.get("/api/catalog/info", dependencies=secured)
    def catalog_info(title: str, artist: str = "", album: str = ""):
        return state["cat"].metadata_candidates(title, artist, album)

    @app.get("/api/taste", dependencies=secured)
    def taste():
        return media.taste_profile(state["db"])

    # -------------------------------------------------------------- AI (on demand only)
    @app.post("/api/ai/similar", dependencies=secured)
    def ai_similar(body: SimilarIn):
        seeds = seeds_from(body)
        if not seeds:
            raise HTTPException(400, "no seed songs")
        count = max(5, min(body.count, 40))
        seed_ids = {x["id"] for x in seeds if x.get("id")}
        model, source, sugg = None, "ai", []
        try:
            data, model = state["ai"].chat_json(
                ai_mod.SYSTEM_MUSIC,
                ai_mod.similar_prompt(seeds, count, media.taste_profile(state["db"]),
                                      media.library_sample(state["nd"], state["db"], 80)))
            sugg = data.get("songs") if isinstance(data, dict) else data
        except AIUnavailable as e:
            log.warning("AI similar unavailable, using YouTube Music radio: %s", e)
            source = "youtube_music"
        if not sugg:
            sugg = non_ai_similar(seeds, count)
            source = "youtube_music"
        res = resolve(sugg or [], state["nd"], state["cat"], annotate, want_catalog=body.include_catalog,
                      exclude_ids=seed_ids)
        return dict(res, model=model, source=source, seeds=len(seeds))

    @app.post("/api/ai/playlist", dependencies=secured)
    def ai_playlist(body: PromptIn):
        if not body.prompt.strip():
            raise HTTPException(400, "empty prompt")
        count = max(5, min(body.count, 50))
        try:
            data, model = state["ai"].chat_json(
                ai_mod.SYSTEM_MUSIC,
                ai_mod.playlist_prompt(body.prompt.strip(), count, media.taste_profile(state["db"]),
                                       media.library_sample(state["nd"], state["db"], 120)))
        except AIUnavailable as e:
            raise HTTPException(503, str(e))
        songs = data.get("songs") if isinstance(data, dict) else data
        res = resolve(songs or [], state["nd"], state["cat"], annotate)
        name = (data.get("name") if isinstance(data, dict) else None) or body.prompt.strip()[:40]
        return dict(res, model=model, source="ai", name=name,
                    description=data.get("description") if isinstance(data, dict) else None)

    @app.post("/api/ai/radio", dependencies=secured)
    def ai_radio(body: RadioIn):
        nd = state["nd"]
        recent = []
        for sd in body.recent[-8:]:
            if sd.title:
                recent.append({"id": sd.id, "title": sd.title, "artist": sd.artist})
            elif sd.id:
                try:
                    x = nd.get_song(sd.id) or {}
                    recent.append({"id": sd.id, "title": media.clean_title(x.get("title")), "artist": x.get("artist")})
                except Exception:
                    pass
        exclude = set(body.exclude_ids) | {x["id"] for x in recent if x.get("id")}
        count = max(3, min(body.count, 20))
        sample = [x for x in media.library_sample(nd, state["db"], 150) if x["id"] not in exclude]
        model, songs = None, []
        try:
            data, model = state["ai"].chat_json(ai_mod.SYSTEM_MUSIC, ai_mod.radio_prompt(recent, count, sample),
                                                max_tokens=1500)
            songs = resolve(data.get("songs") if isinstance(data, dict) else data, nd, state["cat"], annotate,
                            want_catalog=False, exclude_ids=exclude)["library"]
        except AIUnavailable as e:
            log.warning("AI radio unavailable: %s", e)
        if len(songs) < count and recent:
            more = resolve(non_ai_similar(recent[-1:], count * 2), nd, state["cat"], annotate,
                           want_catalog=False, exclude_ids=exclude | {s["id"] for s in songs})["library"]
            songs += more
        if len(songs) < count:
            have = exclude | {s["id"] for s in songs}
            songs += [lib_song(x) for x in nd.random_songs(count * 2) if x["id"] not in have]
        return {"library": songs[:count], "model": model, "source": "ai" if model else "fallback"}

    @app.post("/api/ai/stats", dependencies=secured)
    def ai_stats():
        db = state["db"]
        stats = {
            "taste": media.taste_profile(db),
            "top_playlists": history.top(db, "playlists", 90, 10),
            "top_albums": history.top(db, "albums", 90, 10),
            "by_hour": db.q("SELECT CAST(strftime('%H', ended_at/1000, 'unixepoch', 'localtime') AS INT) AS hour, "
                            "SUM(counted) AS plays FROM plays GROUP BY hour ORDER BY hour"),
            "listened_hours_30d": round((db.one("SELECT SUM(played_ms) AS ms FROM plays WHERE ended_at>=?",
                                                (history.now_ms() - 30 * 86_400_000,))["ms"] or 0) / 3_600_000, 1),
        }
        try:
            data, model = state["ai"].chat_json(
                "You are a friendly music analyst. Answer ONLY with valid JSON.", ai_mod.stats_prompt(stats),
                max_tokens=1500)
        except AIUnavailable as e:
            raise HTTPException(503, str(e))
        return dict(data if isinstance(data, dict) else {"summary": data}, model=model, stats=stats)

    @app.post("/api/ai/metadata/{song_id}", dependencies=secured)
    def ai_metadata(song_id: str):
        try:
            song, path = media.song_file(state["nd"], song_id)
            current = media.read_tags(path)
        except media.MediaError as e:
            raise HTTPException(404, str(e))
        current = {k: v for k, v in current.items() if not k.startswith("_")}
        cands = state["cat"].metadata_candidates(media.clean_title(current.get("title") or song.get("title")),
                                                 (current.get("artist") or song.get("artist") or "").split(",")[0],
                                                 media.clean_title(current.get("album")))
        try:
            data, model = state["ai"].chat_json(ai_mod.SYSTEM_MUSIC, ai_mod.metadata_prompt(current, cands),
                                                max_tokens=1200, temperature=0.2)
        except AIUnavailable as e:
            raise HTTPException(503, str(e))
        suggestion = {k: str(v) for k, v in (data or {}).items() if k in media.EDITABLE and v not in (None, "")}
        return {"current": current, "suggestion": suggestion, "reason": (data or {}).get("reason"),
                "candidates": cands, "model": model}

    # -------------------------------------------------------------- playlists (Navidrome)
    @app.post("/api/playlists", dependencies=secured)
    def create_playlist(body: PlaylistIn):
        try:
            return state["nd"].create_playlist(body.name, body.song_ids)
        except Exception as e:
            raise HTTPException(502, f"Navidrome: {e}")

    @app.post("/api/playlists/{playlist_id}/songs", dependencies=secured)
    def add_playlist_songs(playlist_id: str, body: SongIdsIn):
        try:
            state["nd"].add_to_playlist(playlist_id, body.song_ids)
            return {"ok": True, "added": len(body.song_ids)}
        except Exception as e:
            raise HTTPException(502, f"Navidrome: {e}")

    # -------------------------------------------------------------- tags + lyrics (write into files)
    @app.get("/api/tags/{song_id}", dependencies=secured)
    def get_tags(song_id: str):
        try:
            song, path = media.song_file(state["nd"], song_id)
            return dict(media.read_tags(path), _path=song.get("path"))
        except media.MediaError as e:
            raise HTTPException(404, str(e))

    @app.put("/api/tags/{song_id}", dependencies=secured)
    def put_tags(song_id: str, body: TagsIn):
        try:
            song, path = media.song_file(state["nd"], song_id)
            applied = media.write_tags(path, body.model_dump(), journal_dir=settings.data_dir)
        except media.MediaError as e:
            raise HTTPException(404, str(e))
        except PermissionError:
            raise HTTPException(500, "The hub cannot write to the music folder (mount it read-write)")
        if applied:
            state["nd"].start_scan_safe()
        return {"applied": applied, "rescan": bool(applied)}

    # -------------------------------------------------------------- home charts
    @app.get("/api/home", dependencies=secured)
    def home(limit: int = 20):
        """Chart shelves for the app's home page (each item says whether it is in the library)."""
        return state["charts"].home(history.top, read_archive(), limit=max(1, min(limit, 100)))

    @app.get("/api/home/{shelf_id}", dependencies=secured)
    def home_shelf(shelf_id: str):
        s = state["charts"].shelf(shelf_id, history.top, read_archive())
        if not s:
            raise HTTPException(404, "no such chart")
        return s

    @app.post("/api/home/refresh", dependencies=secured)
    def home_refresh():
        state["charts"].build(force=True)
        return {"ok": True}

    @app.post("/api/home/download", dependencies=secured)
    def home_download(item: ChartDownloadIn):
        try:
            return state["charts"].download(item.model_dump())
        except LookupError as e:
            raise HTTPException(404, str(e))
        except Exception as e:
            raise HTTPException(502, f"Song Drop download failed: {e}")

    # -------------------------------------------------------------- delete / recycle bin
    @app.post("/api/library/delete", dependencies=secured)
    def delete_songs(body: SongIdsIn):
        """Move songs to the recycle bin (restorable for 30 days)."""
        if not body.song_ids:
            raise HTTPException(400, "no songs given")
        if len(body.song_ids) > 500:
            raise HTTPException(400, "at most 500 songs at once")
        return state["trash"].delete(body.song_ids)

    @app.delete("/api/songs/{song_id}", dependencies=secured)
    def delete_song(song_id: str):
        res = state["trash"].delete([song_id])
        if res["failed"]:
            raise HTTPException(404, res["failed"][0]["error"])
        return res["deleted"][0]

    @app.get("/api/trash", dependencies=secured)
    def trash_list(limit: int = 200):
        return state["trash"].list(limit)

    @app.post("/api/trash/{tid}/restore", dependencies=secured)
    def trash_restore(tid: int):
        try:
            return state["trash"].restore(tid)
        except TrashError as e:
            raise HTTPException(404, str(e))

    @app.delete("/api/trash/{tid}", dependencies=secured)
    def trash_purge(tid: int):
        if not state["trash"].purge(tid):
            raise HTTPException(404, "not in the recycle bin")
        return {"ok": True}

    @app.post("/api/lyrics/{song_id}", dependencies=secured)
    def lyrics(song_id: str, save: bool = True):
        try:
            return media.fetch_lyrics(state["nd"], song_id, save=save)
        except media.MediaError as e:
            raise HTTPException(404, str(e))
        except PermissionError:
            raise HTTPException(500, "The hub cannot write to the music folder (mount it read-write)")

    # -------------------------------------------------------------- recognition
    @app.post("/api/recognize", dependencies=secured)
    def recognize_song(file: UploadFile = File(...)):
        data = file.file.read()
        if len(data) < 2000:
            raise HTTPException(400, "recording is empty")
        suffix = os.path.splitext(file.filename or "")[1] or ".m4a"
        hit = recognize.recognize_bytes(data, suffix)
        if not hit.get("engine"):
            return dict(hit, match=None, library=[], catalog=[])
        res = resolve([{"title": hit["title"], "artist": hit.get("artist")}], state["nd"], state["cat"], annotate)
        catalog = res["catalog"]
        if not catalog:
            try:
                catalog = annotate(state["cat"].yt_search(f"{hit['title']} {hit.get('artist') or ''}", 5))
            except Exception:
                catalog = []
        return {"engine": hit["engine"], "tried": hit.get("tried"),
                "match": {k: hit.get(k) for k in ("title", "artist", "album", "year", "cover", "link")},
                "library": res["library"], "catalog": catalog}

    # -------------------------------------------------------------- library tools
    @app.get("/api/library/duplicates", dependencies=secured)
    def duplicates():
        return media.find_duplicates(state["nd"])

    return app


app = create_app()
