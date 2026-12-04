import os
import sys

import pytest
from fastapi.testclient import TestClient

sys.path.insert(0, os.path.dirname(os.path.dirname(__file__)))

from hub import history  # noqa: E402
from hub.config import settings  # noqa: E402
from hub.db import DB  # noqa: E402
from hub.main import create_app  # noqa: E402

TOKEN = "test-token"
H = {"X-Hub-Token": TOKEN}


class FakeSongDrop:
    def __init__(self):
        self.jobs_ = []
        self.n = 0

    def search(self, q, kind="songs"):
        return [
            {"type": "song", "id": "vid1", "title": "Munbe Vaa", "artist": "A.R. Rahman, Shreya Ghoshal",
             "album": "Sillunu Oru Kadhal", "album_id": "MPRE1", "duration": "5:58", "thumb": "t", "music": True},
            {"type": "song", "id": "vid2", "title": "Old One", "artist": "X", "album": "", "album_id": None,
             "duration": "3:00", "thumb": "t", "music": True},
        ]

    def download(self, body):
        self.n += 1
        j = {"id": f"job{self.n}", "status": "queued", "progress": "", "files": [], "skipped": 0, "error": ""}
        self.jobs_.append(j)
        return j

    def jobs(self):
        return list(reversed(self.jobs_))

    def retry(self, jid):
        return {"id": jid}

    def cancel(self, jid):
        for j in self.jobs_:
            if j["id"] == jid:
                j["status"] = "cancelled"
        self.cancelled = getattr(self, "cancelled", []) + [jid]
        return {"id": jid}

    def forget(self, vids):
        self.forgotten = getattr(self, "forgotten", []) + list(vids)
        return {"removed": len(vids)}

    def ping(self):
        return True


class FakeNavidrome:
    def __init__(self):
        self.songs = []
        self.scans = 0

    def configured(self):
        return True

    def ping(self):
        return True

    def start_scan(self):
        self.scans += 1
        return {}

    def search_songs(self, query, count=40):
        return [s for s in self.songs if query.lower() in s["title"].lower()]


@pytest.fixture
def env(tmp_path, monkeypatch):
    archive = tmp_path / "archive.txt"
    archive.write_text("youtube vid2\n")
    monkeypatch.setattr(settings, "songdrop_archive", str(archive))
    db = DB(str(tmp_path / "hub.sqlite3"))
    sd, nd = FakeSongDrop(), FakeNavidrome()
    app = create_app(db=db, songdrop=sd, navidrome=nd, start_tracker=False, token=TOKEN)
    with TestClient(app) as c:
        yield c, db, sd, nd, app



def test_auth_required(env):
    c, *_ = env
    assert c.get("/api/health").status_code == 200
    assert c.get("/api/status").status_code == 401
    assert c.get("/api/status", headers={"Authorization": f"Bearer {TOKEN}"}).status_code == 200


def test_search_annotates_states(env):
    c, *_ = env
    res = c.get("/api/catalog/search", params={"q": "munbe"}, headers=H).json()
    states = {r["id"]: r["state"] for r in res}
    assert states == {"vid1": "new", "vid2": "in_library"}


def test_download_flow_to_available(env):
    c, db, sd, nd, app = env
    d = c.post("/api/downloads", json={"id": "vid1", "title": "Munbe Vaa", "artist": "A.R. Rahman, Shreya Ghoshal",
                                       "album": "Sillunu Oru Kadhal"}, headers=H).json()
    assert d["status"] == "queued" and d["job_id"] == "job1"
    # same song again -> no duplicate job
    again = c.post("/api/downloads", json={"id": "vid1", "title": "Munbe Vaa"}, headers=H).json()
    assert again["id"] == d["id"] and sd.n == 1

    from hub.downloads import DownloadTracker
    t = DownloadTracker(db, sd, nd)

    sd.jobs_[0].update(status="running", progress="[1/1] 42% Munbe Vaa")
    t.tick()
    r = c.get(f"/api/downloads/{d['id']}", headers=H).json()
    assert r["status"] == "downloading" and "42%" in r["progress"]

    sd.jobs_[0].update(status="done", files=["/music/Downloads/YouTube/A.R.Rahman/Sillunu Oru Kadhal/03 - Munbe Vaa.m4a"])
    t.tick()
    r = c.get(f"/api/downloads/{d['id']}", headers=H).json()
    assert r["status"] == "scanning" and r["file_path"].startswith("Downloads/YouTube/")
    assert nd.scans == 1

    nd.songs.append({"id": "nd-77", "title": "Munbe Vaa", "artist": "A.R. Rahman",
                     "path": "Downloads/YouTube/A.R.Rahman/Sillunu Oru Kadhal/03 - Munbe Vaa.m4a"})
    t.tick()
    r = c.get(f"/api/downloads/{d['id']}", headers=H).json()
    assert r["status"] == "available" and r["nd_song_id"] == "nd-77"

    res = c.get("/api/catalog/search", params={"q": "munbe"}, headers=H).json()
    assert res[0]["state"] == "available" and res[0]["nd_song_id"] == "nd-77"
    assert c.get("/api/downloads", params={"active": True}, headers=H).json() == []


def test_skipped_download_links_by_title(env):
    c, db, sd, nd, _ = env
    from hub.downloads import DownloadTracker
    t = DownloadTracker(db, sd, nd)
    d = c.post("/api/downloads", json={"id": "vid2", "title": "Old One", "artist": "X"}, headers=H).json()
    sd.jobs_[0].update(status="done", files=[], skipped=1)
    nd.songs.append({"id": "nd-1", "title": "Old One", "artist": "X", "path": "Other/Old One.mp3"})
    t.tick()
    t.tick()
    assert c.get(f"/api/downloads/{d['id']}", headers=H).json()["nd_song_id"] == "nd-1"


def test_failed_download(env):
    c, db, sd, nd, _ = env
    from hub.downloads import DownloadTracker
    t = DownloadTracker(db, sd, nd)
    d = c.post("/api/downloads", json={"id": "vid1", "title": "Munbe Vaa"}, headers=H).json()
    sd.jobs_[0].update(status="failed", error="ERROR: video unavailable")
    t.tick()
    r = c.get(f"/api/downloads/{d['id']}", headers=H).json()
    assert r["status"] == "failed" and "unavailable" in r["error"]
    r = c.post(f"/api/downloads/{d['id']}/retry", headers=H).json()
    assert r["status"] == "queued"


def _play(c, sid, played, dur=200_000, st="playlist", src="pl1", reason=None, at=None, name="Night Drive"):
    body = {"song": {"id": sid, "title": sid.upper(), "artist": "A", "duration_ms": dur},
            "played_ms": played, "source_type": st, "source_id": src, "source_name": name, "track_count": 10}
    if reason:
        body["end_reason"] = reason
    if at:
        body["ended_at"] = at
    return c.post("/api/plays", json=body, headers=H).json()


def test_play_counting_and_skip(env):
    c, *_ = env
    assert _play(c, "s1", 100_000)["counted"] is True          # half of 200 s
    assert _play(c, "s2", 99_000, reason="skipped")["skipped"] is True
    assert _play(c, "s3", 240_000, dur=900_000)["counted"] is True  # 4-minute cap
    stats = c.get("/api/stats/songs", params={"ids": "s1,s2,s3,zz"}, headers=H).json()
    assert stats["s1"]["plays"] == 1 and stats["s2"]["skips"] == 1 and stats["zz"]["plays"] == 0


def test_playlist_session_rule(env):
    c, *_ = env
    base = 1_700_000_000_000
    r1 = _play(c, "a", 150_000, at=base)
    _play(c, "b", 150_000, at=base + 200_000)
    s = c.get("/api/history/sessions", params={"source_type": "playlist"}, headers=H).json()
    assert len(s) == 1 and s[0]["counted"] == 0 and s[0]["songs_played"] == 2
    r3 = _play(c, "c", 150_000, at=base + 400_000)
    assert r3["session_id"] == r1["session_id"]
    s = c.get("/api/history/sessions", params={"source_type": "playlist"}, headers=H).json()
    assert s[0]["counted"] == 1 and s[0]["completion"] == 0.3

    # long gap -> new session of the same playlist
    r4 = _play(c, "d", 150_000, at=base + 400_000 + 31 * 60_000 + 150_000)
    assert r4["session_id"] != r1["session_id"]
    # different source -> new session
    r5 = _play(c, "e", 150_000, st="album", src="al1", at=base + 400_000 + 40 * 60_000)
    assert r5["session_id"] not in (r1["session_id"], r4["session_id"])

    st = c.get("/api/stats/sources", params={"source_type": "playlist", "ids": "pl1"}, headers=H).json()
    assert st["pl1"]["plays"] == 1 and st["pl1"]["sessions"] == 2


def test_session_counts_by_time(env):
    c, *_ = env
    base = 1_700_000_000_000
    _play(c, "long1", 330_000, dur=660_000, at=base)              # 5.5 min, counted (half)
    _play(c, "long2", 330_000, dur=660_000, at=base + 340_000)   # 11 min total
    s = c.get("/api/history/sessions", headers=H).json()
    assert s[0]["counted"] == 1 and s[0]["songs_played"] == 2


def test_history_and_top(env):
    c, *_ = env
    for i in range(3):
        _play(c, "hit", 150_000)
    _play(c, "other", 150_000)
    h = c.get("/api/history/songs", params={"limit": 2}, headers=H).json()
    assert len(h) == 2 and h[0]["song_id"] == "other" and h[0]["source_name"] == "Night Drive"
    top = c.get("/api/stats/top", params={"kind": "songs"}, headers=H).json()
    assert top[0]["id"] == "hit" and top[0]["plays"] == 3
    topp = c.get("/api/stats/top", params={"kind": "playlists"}, headers=H).json()
    assert topp[0]["id"] == "pl1" and topp[0]["name"] == "Night Drive"


def test_batch_is_ordered(env):
    c, *_ = env
    base = 1_700_000_000_000
    evs = [{"song": {"id": x, "duration_ms": 200_000}, "played_ms": 150_000, "source_type": "album",
            "source_id": "al", "ended_at": base + i * 160_000} for i, x in reversed(list(enumerate("xyz")))]
    out = c.post("/api/plays/batch", json={"events": evs}, headers=H).json()
    assert len({o["session_id"] for o in out}) == 1


def test_is_counted_rules():
    assert history.is_counted(30_000, None)
    assert not history.is_counted(29_000, 0)
