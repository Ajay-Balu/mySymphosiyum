"""Home charts: sources with fallbacks, library matching, history shelf and chart downloads."""
from fastapi.testclient import TestClient

from hub import charts as charts_mod
from hub.charts import ChartSources, key_of
from hub.config import settings
from hub.db import DB
from hub.main import create_app
from tests.test_hub import FakeSongDrop
from tests.test_v2 import LIB, TOKEN, H, FakeAI, FakeCatalog, FakeND

import pytest


class FakeSources:
    def __init__(self, fail_saavn=False):
        self.fail_saavn = fail_saavn
        self.calls = []

    def fetch(self, spec):
        self.calls.append(spec[:2])
        if spec[0] == "saavn":
            if self.fail_saavn:
                raise RuntimeError("JioSaavn changed")
            return [{"title": 'Munbe Vaa (From "Sillunu Oru Kadhal")', "artist": "A.R. Rahman", "album": "SOK",
                     "duration": "5:58", "thumb": "s.jpg", "video_id": None},
                    {"title": "Veezha Veera", "artist": "Sai Abhyankkar, Tippu", "album": "", "duration": "3:56",
                     "thumb": "v.jpg", "video_id": None}], "JioSaavn"
        return [{"title": "Ondra Iranda", "artist": "Harris Jayaraj", "album": "", "duration": "4:52",
                 "thumb": "o.jpg", "video_id": "vid-ondra"},
                {"title": "Brand New Hit", "artist": "Somebody", "album": "", "duration": "3:00",
                 "thumb": "b.jpg", "video_id": "vid-new"}], "YouTube Music"


@pytest.fixture
def make(tmp_path, monkeypatch):
    archive = tmp_path / "archive.txt"
    archive.write_text("")
    monkeypatch.setattr(settings, "songdrop_archive", str(archive))
    monkeypatch.setattr(settings, "data_dir", str(tmp_path))
    clients = []

    def _make(sources):
        db = DB(str(tmp_path / f"c{len(clients)}.sqlite3"))
        app = create_app(db=db, songdrop=FakeSongDrop(), navidrome=FakeND(list(LIB)), start_tracker=False,
                         token=TOKEN, ai=FakeAI({}), catalog=FakeCatalog(), chart_sources=sources)
        c = TestClient(app)
        c.__enter__()
        clients.append(c)
        return c
    yield _make
    for c in clients:
        c.__exit__(None, None, None)


def test_home_shelves_match_library(make):
    c = make(FakeSources())
    r = c.get("/api/home", headers=H).json()
    ids = [s["id"] for s in r["shelves"]]
    assert ids[0] == "tamil_top50" and "india_weekly" in ids and "tamil_today" in ids
    assert "your_top_week" not in ids                         # no plays yet -> hidden
    tamil = r["shelves"][0]
    munbe, veezha = tamil["items"]
    assert munbe["state"] == "library" and munbe["nd_song_id"] == "s3" and munbe["rank"] == 1
    assert veezha["state"] == "new" and veezha["video_id"] is None
    india = next(s for s in r["shelves"] if s["id"] == "india_weekly")
    assert india["items"][0]["state"] == "library" and india["items"][1]["video_id"] == "vid-new"
    assert india["subtitle"].endswith("YouTube Music") and india["in_library"] == 1


def test_saavn_failure_falls_back_to_youtube(make):
    c = make(FakeSources(fail_saavn=True))
    r = c.get("/api/home", headers=H).json()
    tamil = next(s for s in r["shelves"] if s["id"] == "tamil_top50")
    assert tamil["source"] == "YouTube Music" and tamil["subtitle"] == "This week · YouTube Music"
    assert all(s["id"] != "most_searched_tamil" for s in r["shelves"])   # no fallback -> hidden


def test_your_top_week_and_single_shelf(make):
    c = make(FakeSources())
    for _ in range(2):
        c.post("/api/plays", headers=H, json={"song": {"id": "s1", "title": "Ondra Iranda", "artist": "Harris Jayaraj",
                                                       "duration_ms": 292000},
                                              "played_ms": 200000, "reason": "completed", "source_type": "queue"})
    r = c.get("/api/home/your_top_week", headers=H)
    assert r.status_code == 200
    top = r.json()["items"]
    assert top[0]["nd_song_id"] == "s1" and top[0]["state"] == "library" and top[0]["plays"] == 2
    assert c.get("/api/home/nope", headers=H).status_code == 404


def test_chart_download_tracks_state(make):
    c = make(FakeSources())
    d = c.post("/api/home/download", headers=H, json={"title": "Veezha Veera", "artist": "Sai Abhyankkar, Tippu"})
    assert d.status_code == 200 and d.json()["status"] == "queued"
    tamil = c.get("/api/home/tamil_top50", headers=H).json()
    veezha = tamil["items"][1]
    assert veezha["video_id"] == d.json()["video_id"] and veezha["state"] == "queued"
    assert c.post("/api/home/download", headers=H, json={"title": "Unknown Song"}).status_code == 404


def test_saavn_parser_cleans_entities():
    class Resp:
        def __init__(self, data):
            self.data = data

        def raise_for_status(self):
            pass

        def json(self):
            return self.data

    class Http:
        def get(self, url, params=None, cookies=None):
            if params["__call"] == "content.getCharts":
                return Resp([{"title": "Tamil: India Superhits Top 50", "perma_url": "https://x/featured/t/TOK__"}])
            assert params["token"] == "TOK__" and cookies == {"L": "tamil"}
            return Resp({"list": [{"type": "song", "title": "FA FA FA (From &quot;O.M&quot;)", "image": "a-150x150.jpg",
                                   "more_info": {"album": "O.M", "duration": "201",
                                                 "artistMap": {"primary_artists": [{"name": "Sai Abhyankkar"}]}}}]})

    items = ChartSources(client=Http()).saavn_chart("Tamil: India Superhits Top 50", "tamil", "OLD")
    assert items == [{"title": "FA FA FA", "artist": "Sai Abhyankkar", "album": "O.M",
                      "duration": "3:21", "thumb": "a-500x500.jpg", "video_id": None}]
    assert key_of('FA FA FA (From "O.M")', "Sai Abhyankkar, X") == "fafafa|saiabhyankkar"
