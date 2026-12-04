"""Recycle bin (delete / restore / purge) and stopping downloads."""
import os

import pytest
from fastapi.testclient import TestClient

from hub import trash as trash_mod
from hub.config import settings
from hub.db import DB
from hub.main import create_app
from tests.test_hub import FakeSongDrop
from tests.test_v2 import TOKEN, H, FakeAI, FakeCatalog, FakeND


class Sources:
    def fetch(self, spec):
        return [], "x"


@pytest.fixture
def env(tmp_path, monkeypatch):
    music = tmp_path / "music"
    (music / "Albums" / "kk").mkdir(parents=True)
    (music / "Albums" / "kk" / "ondra.mp3").write_bytes(b"ID3 fake audio")
    (music / "Albums" / "kk" / "ondra.lrc").write_text("[00:01.00] hi")
    (music / "Albums" / "kk" / "uyirin.mp3").write_bytes(b"ID3 other")
    archive = tmp_path / "archive.txt"
    archive.write_text("")
    monkeypatch.setattr(settings, "music_dir", str(music))
    monkeypatch.setattr(settings, "navidrome_music_root", "/music")
    monkeypatch.setattr(settings, "songdrop_archive", str(archive))
    monkeypatch.setattr(settings, "data_dir", str(tmp_path))
    nd = FakeND([
        {"id": "s1", "title": "Ondra Iranda", "artist": "Harris Jayaraj", "album": "Kaakha Kaakha", "path": "Albums/kk/ondra.mp3"},
        {"id": "s2", "title": "Uyirin Uyire", "artist": "Harris Jayaraj", "album": "Kaakha Kaakha", "path": "Albums/kk/uyirin.mp3"},
    ])
    sd = FakeSongDrop()
    db = DB(str(tmp_path / "hub.sqlite3"))
    app = create_app(db=db, songdrop=sd, navidrome=nd, start_tracker=False, token=TOKEN, ai=FakeAI({}),
                     catalog=FakeCatalog(), chart_sources=Sources())
    c = TestClient(app)
    c.__enter__()
    yield c, music, nd, sd, db
    c.__exit__(None, None, None)


def test_delete_moves_to_bin_and_restore(env):
    c, music, nd, sd, db = env
    db.x("INSERT INTO downloads(video_id, status, nd_song_id, created_at, updated_at) VALUES('vidX','available','s1',1,1)")
    r = c.post("/api/library/delete", headers=H, json={"song_ids": ["s1", "nope"]}).json()
    assert [d["song_id"] for d in r["deleted"]] == ["s1"] and r["failed"][0]["id"] == "nope"
    tid = r["deleted"][0]["id"]
    assert not (music / "Albums/kk/ondra.mp3").exists() and not (music / "Albums/kk/ondra.lrc").exists()
    binned = music / trash_mod.BIN / str(tid) / "Albums/kk/ondra.mp3"
    assert binned.exists() and (music / trash_mod.BIN / ".ndignore").exists()
    assert (music / "Albums/kk/uyirin.mp3").exists() and nd.scans >= 1
    assert sd.forgotten == ["vidX"]
    assert db.one("SELECT status FROM downloads WHERE video_id='vidX'")["status"] == "deleted"

    lst = c.get("/api/trash", headers=H).json()
    assert len(lst) == 1 and lst[0]["title"] == "Ondra Iranda" and lst[0]["expires_at"] > lst[0]["deleted_at"]

    assert c.post(f"/api/trash/{tid}/restore", headers=H).status_code == 200
    assert (music / "Albums/kk/ondra.mp3").read_bytes() == b"ID3 fake audio"
    assert (music / "Albums/kk/ondra.lrc").exists()
    assert c.get("/api/trash", headers=H).json() == []
    assert c.post(f"/api/trash/{tid}/restore", headers=H).status_code == 404


def test_purge_and_folder_cleanup(env):
    c, music, nd, sd, db = env
    tids = [d["id"] for d in c.post("/api/library/delete", headers=H, json={"song_ids": ["s1", "s2"]}).json()["deleted"]]
    assert not (music / "Albums" / "kk").exists()          # empty album folder removed
    assert c.delete(f"/api/trash/{tids[0]}", headers=H).status_code == 200
    assert not (music / trash_mod.BIN / str(tids[0])).exists()
    db.x("UPDATE trash SET deleted_at=1 WHERE id=?", (tids[1],))   # pretend it is old
    from hub.main import create_app as _  # noqa: F401
    t = trash_mod.Trash(db, nd, None, sd)
    assert t.purge() == 1 and c.get("/api/trash", headers=H).json() == []


def test_stop_download_and_download_again(env):
    c, music, nd, sd, db = env
    d = c.post("/api/downloads", headers=H, json={"id": "vid1", "title": "Munbe Vaa", "artist": "A.R. Rahman"}).json()
    r = c.post(f"/api/downloads/{d['id']}/cancel", headers=H).json()
    assert r["status"] == "cancelled" and sd.cancelled == [d["job_id"]]
    res = c.get("/api/catalog/search", headers=H, params={"q": "munbe"}).json()
    assert next(x for x in res if x["id"] == "vid1")["state"] == "new"
    again = c.post("/api/downloads", headers=H, json={"id": "vid1", "title": "Munbe Vaa"}).json()
    assert again["id"] != d["id"] and again["status"] == "queued"
    assert c.get("/api/downloads?active=true", headers=H).json()[0]["id"] == again["id"]


def test_remove_finished_download_goes_to_bin(env):
    c, music, nd, sd, db = env
    did = db.x("INSERT INTO downloads(video_id, job_id, status, nd_song_id, created_at, updated_at) "
               "VALUES('vidY','j9','available','s2',1,1)")
    r = c.post(f"/api/downloads/{did}/cancel", headers=H).json()
    assert r["status"] == "deleted" and not (music / "Albums/kk/uyirin.mp3").exists()
    assert c.get("/api/trash", headers=H).json()[0]["song_id"] == "s2" and sd.forgotten == ["vidY"]
