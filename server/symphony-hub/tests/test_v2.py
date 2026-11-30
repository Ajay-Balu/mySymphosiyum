"""Hub v0.2: AI gateway, similar/playlist/radio, catalog, tags, lyrics, recognition, duplicates."""
import json
import os
import subprocess
import sys

import httpx
import pytest
from fastapi.testclient import TestClient

sys.path.insert(0, os.path.dirname(os.path.dirname(__file__)))

from hub import ai as ai_mod  # noqa: E402
from hub import media, recognize  # noqa: E402
from hub.ai import AIGateway, AIUnavailable, extract_json  # noqa: E402
from hub.catalog import match_library, norm  # noqa: E402
from hub.config import settings  # noqa: E402
from hub.db import DB  # noqa: E402
from hub.main import create_app  # noqa: E402
from tests.test_hub import FakeSongDrop  # noqa: E402

TOKEN = "t"
H = {"X-Hub-Token": TOKEN}


class FakeND:
    def __init__(self, songs=None):
        self.songs = songs or []
        self.scans = 0
        self.playlists = {}

    def configured(self):
        return True

    def ping(self):
        return True

    def start_scan(self):
        self.scans += 1

    def start_scan_safe(self):
        self.scans += 1

    def search_songs(self, query, count=40, offset=0):
        q = query.lower().split()
        hits = [s for s in self.songs if all(w in (s["title"] + " " + s["artist"]).lower() for w in q)]
        return hits[offset:offset + count]

    def get_song(self, sid):
        return next((s for s in self.songs if s["id"] == sid), None)

    def random_songs(self, size=50):
        return self.songs[:size]

    def playlist_songs(self, pid):
        return [self.get_song(i) for i in self.playlists.get(pid, [])], {"id": pid}

    def album_songs(self, aid):
        return [s for s in self.songs if s.get("albumId") == aid], {"id": aid}

    def create_playlist(self, name, ids):
        self.playlists["new"] = list(ids)
        return {"id": "new", "name": name}

    def add_to_playlist(self, pid, ids):
        self.playlists.setdefault(pid, []).extend(ids)


class FakeAI:
    def __init__(self, answer=None, fail=False):
        self.answer, self.fail, self.calls = answer, fail, []
        self.providers = [{"name": "Fake", "models": ["m1"]}]

    def chat_json(self, system, user, **kw):
        self.calls.append(user)
        if self.fail:
            raise AIUnavailable("down")
        return self.answer, "Fake/m1"


class FakeCatalog:
    def yt_best_match(self, title, artist):
        if "unknown" in title.lower():
            return None
        return {"type": "song", "id": "yt-" + norm(title)[:8], "title": title, "artist": artist, "album": "",
                "album_id": None, "duration": "4:00", "thumb": "", "music": True}

    def yt_related(self, vid, limit=25):
        return [{"type": "song", "id": "rel1", "title": "Related Hit", "artist": "Yuvan", "album": "",
                 "album_id": None, "duration": "", "thumb": "", "music": True}]

    def yt_search(self, q, limit=10):
        return [self.yt_best_match(q, "")]

    def lastfm_similar(self, *a, **k):
        return []

    def deezer_similar(self, *a, **k):
        return []

    def metadata_candidates(self, title, artist, album=""):
        return [{"source": "musicbrainz", "title": title, "artist": artist, "album": "Kaakha Kaakha"}]


LIB = [
    {"id": "s1", "title": "Ondra Iranda", "artist": "Harris Jayaraj", "album": "Kaakha Kaakha", "albumId": "a1",
     "duration": 292, "path": "Albums/kk/ondra.mp3"},
    {"id": "s2", "title": "Uyirin Uyire", "artist": "Harris Jayaraj", "album": "Kaakha Kaakha", "albumId": "a1",
     "duration": 300, "path": "Albums/kk/uyirin.mp3"},
    {"id": "s3", "title": "Munbe Vaa", "artist": "A.R. Rahman", "album": "Sillunu Oru Kadhal", "albumId": "a2",
     "duration": 358, "path": "Albums/sok/munbe.m4a"},
    {"id": "s4", "title": "Munbe Vaa - MassTamilan.com", "artist": "A.R. Rahman", "album": "SOK", "albumId": "a3",
     "duration": 357, "path": "Other/munbe2.mp3"},
]


@pytest.fixture
def make(tmp_path, monkeypatch):
    archive = tmp_path / "archive.txt"
    archive.write_text("")
    monkeypatch.setattr(settings, "songdrop_archive", str(archive))
    monkeypatch.setattr(settings, "music_dir", str(tmp_path / "music"))
    monkeypatch.setattr(settings, "data_dir", str(tmp_path))

    clients = []

    def _make(ai=None, nd=None):
        db = DB(str(tmp_path / f"hub{len(clients)}.sqlite3"))
        app = create_app(db=db, songdrop=FakeSongDrop(), navidrome=nd or FakeND(list(LIB)), start_tracker=False,
                         token=TOKEN, ai=ai or FakeAI({"songs": []}), catalog=FakeCatalog())
        c = TestClient(app)
        c.__enter__()  # run the lifespan (creates the tracker, AI and catalog state)
        clients.append(c)
        return c
    yield _make
    for c in clients:
        c.__exit__(None, None, None)


# ---------------------------------------------------------------- AI gateway
def test_extract_json_variants():
    assert extract_json('{"a":1}') == {"a": 1}
    assert extract_json('Sure!\n```json\n{"songs":[{"title":"x"}]}\n```') == {"songs": [{"title": "x"}]}
    assert extract_json('<think>hmm {not json}</think> Here: {"ok": true} done') == {"ok": True}
    assert extract_json('list: [{"t": "a]b"}] trailing') == [{"t": "a]b"}]
    with pytest.raises(ValueError):
        extract_json("no json here")


def test_gateway_falls_back_across_models():
    calls = []

    def handler(req):
        body = json.loads(req.content)
        calls.append(body["model"])
        if body["model"] == "slow":
            return httpx.Response(504, text="timeout")
        if body["model"] == "chatty":
            return httpx.Response(200, json={"choices": [{"message": {"content": "I cannot JSON"}}]})
        return httpx.Response(200, json={"model": "good-x", "choices": [{"message": {"content": '{"ok":1}'}}]})

    gw = AIGateway(providers=[{"name": "P1", "base_url": "http://p1/v1", "api_key": "k", "models": ["slow", "chatty"]},
                              {"name": "P2", "base_url": "http://p2/v1", "api_key": "", "models": ["good"]}],
                   client=httpx.Client(transport=httpx.MockTransport(handler)))
    data, model = gw.chat_json("s", "u")
    assert data == {"ok": 1} and model == "P2/good-x" and calls == ["slow", "chatty", "good"]
    gw.chat_json("s", "u")
    assert calls[-1] == "good"  # last good model is tried first


def test_gateway_all_fail():
    gw = AIGateway(providers=[], client=httpx.Client())
    with pytest.raises(AIUnavailable):
        gw.chat_json("s", "u")


# ---------------------------------------------------------------- matching
def test_match_library_ignores_site_suffix():
    nd = FakeND(list(LIB))
    assert match_library(nd, "Ondra Iranda", "Harris Jayaraj")["id"] == "s1"
    assert match_library(nd, "Munbe Vaa", "A.R. Rahman")["id"] in ("s3", "s4")
    assert match_library(nd, "Nonexistent", "Nobody") is None


# ---------------------------------------------------------------- AI endpoints
def test_ai_similar_splits_library_and_catalog(make):
    ai = FakeAI({"songs": [{"title": "Uyirin Uyire", "artist": "Harris Jayaraj", "reason": "same film"},
                           {"title": "Vaseegara", "artist": "Bombay Jayashri"},
                           {"title": "Unknown Song", "artist": "X"}]})
    c = make(ai=ai)
    r = c.post("/api/ai/similar", json={"seeds": [{"id": "s1"}], "count": 10}, headers=H).json()
    assert [s["id"] for s in r["library"]] == ["s2"] and r["library"][0]["reason"] == "same film"
    assert r["catalog"][0]["title"] == "Vaseegara" and r["catalog"][0]["state"] == "new"
    assert r["not_found"][0]["title"] == "Unknown Song"
    assert r["source"] == "ai" and r["model"] == "Fake/m1"
    assert "Ondra Iranda" in ai.calls[0]  # seed resolved from Navidrome id


def test_ai_similar_falls_back_to_youtube_radio(make):
    c = make(ai=FakeAI(fail=True))
    r = c.post("/api/ai/similar", json={"seeds": [{"title": "Ondra Iranda", "artist": "Harris"}]}, headers=H).json()
    assert r["source"] == "youtube_music" and r["catalog"][0]["title"] == "Related Hit"


def test_ai_similar_from_playlist(make):
    nd = FakeND(list(LIB))
    nd.playlists["p1"] = ["s1", "s2"]
    ai = FakeAI({"songs": [{"title": "Munbe Vaa", "artist": "A.R. Rahman"}, {"title": "Ondra Iranda", "artist": "Harris Jayaraj"}]})
    c = make(ai=ai, nd=nd)
    r = c.post("/api/ai/similar", json={"playlist_id": "p1"}, headers=H).json()
    ids = [s["id"] for s in r["library"]]
    assert "s1" not in ids and ids[0] in ("s3", "s4")  # songs already in the playlist are excluded


def test_ai_playlist(make):
    ai = FakeAI({"name": "Night Drive", "description": "calm", "songs": [
        {"title": "Munbe Vaa", "artist": "A.R. Rahman"}, {"title": "Vaseegara", "artist": "Bombay Jayashri"}]})
    c = make(ai=ai)
    r = c.post("/api/ai/playlist", json={"prompt": "90s melodies for a night drive"}, headers=H).json()
    assert r["name"] == "Night Drive" and len(r["library"]) == 1 and len(r["catalog"]) == 1
    assert c.post("/api/ai/playlist", json={"prompt": "x"}, headers=H).status_code == 200
    bad = make(ai=FakeAI(fail=True)).post("/api/ai/playlist", json={"prompt": "x"}, headers=H)
    assert bad.status_code == 503


def test_ai_radio_library_only_with_fallbacks(make):
    ai = FakeAI({"songs": [{"title": "Uyirin Uyire", "artist": "Harris Jayaraj"}, {"title": "Vaseegara", "artist": "X"}]})
    c = make(ai=ai)
    r = c.post("/api/ai/radio", json={"recent": [{"id": "s1"}], "count": 3}, headers=H).json()
    ids = [s["id"] for s in r["library"]]
    assert ids[0] == "s2" and "s1" not in ids and len(ids) == 3  # topped up with random library songs
    r2 = make(ai=FakeAI(fail=True)).post("/api/ai/radio", json={"recent": [{"id": "s1"}], "count": 3}, headers=H).json()
    assert r2["source"] == "fallback" and len(r2["library"]) == 3


def test_ai_stats_and_metadata(make, tmp_path):
    c = make(ai=FakeAI({"summary": ["You love Harris"], "suggestions": ["Try Yuvan"]}))
    r = c.post("/api/ai/stats", headers=H).json()
    assert r["summary"] == ["You love Harris"] and "taste" in r["stats"]
    path = tmp_path / "music" / "Albums" / "kk"
    path.mkdir(parents=True)
    _make_mp3(str(path / "ondra.mp3"), title="Ondra Iranda - MassTamilan.com")
    c2 = make(ai=FakeAI({"title": "Ondra Iranda", "album": "Kaakha Kaakha", "artist": "", "reason": "removed site"}))
    r = c2.post("/api/ai/metadata/s1", headers=H).json()
    assert r["suggestion"] == {"title": "Ondra Iranda", "album": "Kaakha Kaakha"}
    assert r["current"]["title"] == "Ondra Iranda - MassTamilan.com"


# ---------------------------------------------------------------- files: tags + lyrics
def _make_mp3(path, title="Song", fmt="mp3"):
    subprocess.run(["ffmpeg", "-y", "-loglevel", "error", "-f", "lavfi", "-i", "sine=frequency=440:duration=2",
                    "-metadata", f"title={title}", "-metadata", "artist=Harris Jayaraj", path], check=True)


@pytest.mark.parametrize("ext", ["mp3", "m4a", "flac"])
def test_tags_roundtrip_and_journal(make, tmp_path, ext):
    d = tmp_path / "music" / "Albums" / "kk"
    d.mkdir(parents=True)
    f = d / f"ondra.{ext}"
    _make_mp3(str(f), title="Old Title")
    nd = FakeND([dict(LIB[0], path=f"Albums/kk/ondra.{ext}")])
    c = make(nd=nd)
    t = c.get("/api/tags/s1", headers=H).json()
    assert t["title"] == "Old Title" and t["artist"] == "Harris Jayaraj" and t["_has_lyrics"] is False
    r = c.put("/api/tags/s1", json={"title": "Ondra Iranda", "album": "Kaakha Kaakha", "date": "2003",
                                    "artist": "Harris Jayaraj"}, headers=H).json()
    assert r["applied"] == {"title": "Ondra Iranda", "album": "Kaakha Kaakha", "date": "2003"} and nd.scans == 1
    t = c.get("/api/tags/s1", headers=H).json()
    assert t["title"] == "Ondra Iranda" and t["album"] == "Kaakha Kaakha"
    journal = (tmp_path / "tag-history.jsonl").read_text().splitlines()
    assert json.loads(journal[-1])["before"]["title"] == "Old Title"
    assert c.get("/api/tags/nope", headers=H).status_code == 404


@pytest.mark.parametrize("ext", ["mp3", "m4a", "flac"])
def test_lyrics_fetch_embed_and_sidecar(make, tmp_path, monkeypatch, ext):
    d = tmp_path / "music" / "Albums" / "kk"
    d.mkdir(parents=True)
    f = d / f"ondra.{ext}"
    _make_mp3(str(f))
    synced = "[00:01.00] Ondra iranda aasaigal\n[00:05.00] Ellame sollave"

    def handler(req):
        if req.url.path == "/api/get":
            assert req.url.params["track_name"] == "Ondra Iranda"
            return httpx.Response(200, json={"trackName": "Ondra Iranda", "artistName": "Harris Jayaraj",
                                             "syncedLyrics": synced, "plainLyrics": "x"})
        return httpx.Response(404)

    real_client = httpx.Client
    monkeypatch.setattr(media.httpx, "Client", lambda **kw: real_client(transport=httpx.MockTransport(handler)))
    nd = FakeND([dict(LIB[0], title="Ondra Iranda - MassTamilan.com", path=f"Albums/kk/ondra.{ext}")])
    c = make(nd=nd)
    r = c.post("/api/lyrics/s1", headers=H).json()
    assert r["synced"] and r["embedded"] and nd.scans == 1
    assert (d / "ondra.lrc").read_text(encoding="utf-8") == synced
    assert media.has_lyrics(str(f))
    import mutagen
    tags = mutagen.File(str(f)).tags
    text = (tags["\xa9lyr"][0] if ext == "m4a" else
            str(tags.getall("USLT")[0]) if ext == "mp3" else tags["LYRICS"][0])
    assert "Ondra iranda aasaigal" in text


def test_lyrics_search_fallback_picks_best():
    def handler(req):
        if req.url.path == "/api/get":
            return httpx.Response(404)
        return httpx.Response(200, json=[
            {"trackName": "Other", "artistName": "X", "plainLyrics": "no"},
            {"trackName": "Munbe Vaa", "artistName": "A.R. Rahman", "duration": 357, "syncedLyrics": "[00:01.00] yes"}])
    d = media.lrclib_lookup(httpx.Client(transport=httpx.MockTransport(handler)), "Munbe Vaa", "A.R. Rahman", "", 358)
    assert d["syncedLyrics"] == "[00:01.00] yes"


# ---------------------------------------------------------------- recognition
def test_recognize_chain_and_resolution(make, monkeypatch):
    order = []

    def no(path):
        order.append("shazam")
        return None

    def yes(path):
        order.append("acoustid")
        return {"title": "Munbe Vaa", "artist": "A.R. Rahman", "album": "Sillunu Oru Kadhal"}

    monkeypatch.setattr(recognize, "ENGINES", [("ShazamIO", no, lambda: True), ("AcoustID", yes, lambda: True),
                                               ("AudD", no, lambda: False)])
    monkeypatch.setattr(recognize, "to_wav", lambda p: p)
    c = make()
    r = c.post("/api/recognize", files={"file": ("clip.m4a", b"x" * 5000, "audio/mp4")}, headers=H).json()
    assert r["engine"] == "AcoustID" and order == ["shazam", "acoustid"]
    assert r["match"]["title"] == "Munbe Vaa" and r["library"][0]["id"] in ("s3", "s4")
    assert r["tried"] == ["ShazamIO: no match", "AcoustID: match"]

    monkeypatch.setattr(recognize, "ENGINES", [("ShazamIO", no, lambda: True), ("AudD", no, lambda: False)])
    r = c.post("/api/recognize", files={"file": ("clip.m4a", b"x" * 5000, "audio/mp4")}, headers=H).json()
    assert r["match"] is None and r["tried"] == ["ShazamIO: no match", "AudD: not configured"]
    assert c.post("/api/recognize", files={"file": ("c.m4a", b"x", "audio/mp4")}, headers=H).status_code == 400


# ---------------------------------------------------------------- library tools
def test_duplicates_and_playlists(make):
    nd = FakeND(list(LIB))
    c = make(nd=nd)
    r = c.get("/api/library/duplicates", headers=H).json()
    assert r["scanned"] == 4 and len(r["groups"]) == 1 and {s["id"] for s in r["groups"][0]} == {"s3", "s4"}
    p = c.post("/api/playlists", json={"name": "AI mix", "song_ids": ["s1", "s3"]}, headers=H).json()
    assert p["id"] == "new" and nd.playlists["new"] == ["s1", "s3"]
    c.post("/api/playlists/new/songs", json={"song_ids": ["s2"]}, headers=H)
    assert nd.playlists["new"] == ["s1", "s3", "s2"]


def test_taste_profile_and_status(make):
    c = make()
    for _ in range(2):
        c.post("/api/plays", json={"song": {"id": "s1", "title": "Ondra Iranda", "artist": "Harris Jayaraj",
                                            "duration_ms": 200000}, "played_ms": 150000}, headers=H)
    t = c.get("/api/taste", headers=H).json()
    assert t["top_artists"][0] == {"artist": "Harris Jayaraj", "plays": 2}
    s = c.get("/api/status", headers=H).json()
    assert s["version"] == "0.2.0" and "ai" in s["features"] and s["recognition"][0] == "ShazamIO"


def test_prompts_mention_inputs():
    p = ai_mod.playlist_prompt("rainy day", 10, {"top_artists": [{"artist": "Ilaiyaraaja"}]},
                               [{"title": "Munbe Vaa", "artist": "A.R. Rahman"}])
    assert "rainy day" in p and "Ilaiyaraaja" in p and "Munbe Vaa" in p


def test_real_path_mapping_and_self_heal(make, tmp_path, monkeypatch):
    d = tmp_path / "music" / "Downloads"
    d.mkdir(parents=True)
    f = d / "x.mp3"
    _make_mp3(str(f))
    monkeypatch.setattr(settings, "navidrome_music_root", "/nd-music")
    assert media.resolve_path("/nd-music/Downloads/x.mp3") == str(f)
    assert media.resolve_path("Downloads/x.mp3") == str(f)
    assert media.resolve_path("Artist/Album/Fake.mp3") is None

    class HealingND(FakeND):
        healed = 0

        def ensure_real_paths(self):
            self.healed += 1
            self.songs[0]["path"] = "/nd-music/Downloads/x.mp3"
            return 1

    nd = HealingND([dict(LIB[0], path="Harris Jayaraj/Kaakha Kaakha/Ondra.mp3")])
    song, path = media.song_file(nd, "s1")
    assert path == str(f) and nd.healed == 1


def test_gateway_retries_without_json_mode_on_400():
    seen = []

    def handler(req):
        body = json.loads(req.content)
        seen.append("response_format" in body)
        if "response_format" in body:
            return httpx.Response(400, text="unknown field response_format")
        return httpx.Response(200, json={"choices": [{"message": {"content": '{"ok":2}'}}]})

    gw = AIGateway(providers=[{"name": "P", "base_url": "http://p/v1", "api_key": "", "models": ["m"]}],
                   client=httpx.Client(transport=httpx.MockTransport(handler)))
    assert gw.chat_json("s", "u")[0] == {"ok": 2} and seen == [True, False]


def test_fake_synced_lyrics_are_reported_as_plain(make, tmp_path, monkeypatch):
    d = tmp_path / "music" / "A"
    d.mkdir(parents=True)
    _make_mp3(str(d / "x.mp3"))
    real_client = httpx.Client
    monkeypatch.setattr(media.httpx, "Client", lambda **kw: real_client(transport=httpx.MockTransport(
        lambda req: httpx.Response(200, json={"trackName": "Ondra Iranda", "artistName": "H",
                                              "syncedLyrics": "line one\nline two", "plainLyrics": "line one\nline two"}))))
    nd = FakeND([dict(LIB[0], path="A/x.mp3")])
    r = make(nd=nd).post("/api/lyrics/s1?save=false", headers=H).json()
    assert r["synced"] is False and r["lyrics"].startswith("line one")
