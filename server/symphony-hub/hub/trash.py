"""Recycle bin for songs deleted from the app.

Files move to MUSIC_DIR/.symphony-recycle-bin/<id>/<original relative path> (with their .lrc),
which Navidrome skips (hidden folder + .ndignore). They can be restored for 30 days; after that
the background purge deletes them for good. Song Drop is told to forget the video id so the song
can be downloaded again.
"""
import logging
import os
import shutil
import threading

from . import media
from .config import settings
from .db import now_ms

log = logging.getLogger("hub.trash")

BIN = ".symphony-recycle-bin"
KEEP_DAYS = 30
SIDECARS = (".lrc",)

SCHEMA = """
CREATE TABLE IF NOT EXISTS trash (
    id          INTEGER PRIMARY KEY AUTOINCREMENT,
    song_id     TEXT, title TEXT, artist TEXT, album TEXT, cover_art TEXT, duration INTEGER,
    rel_path    TEXT NOT NULL,             -- original path relative to MUSIC_DIR
    deleted_at  INTEGER NOT NULL,
    restored_at INTEGER, purged_at INTEGER
)"""


class TrashError(Exception):
    pass


def bin_root():
    return os.path.join(settings.music_dir, BIN)


def _ensure_bin():
    root = bin_root()
    os.makedirs(root, exist_ok=True)
    marker = os.path.join(root, ".ndignore")
    if not os.path.exists(marker):
        with open(marker, "w") as f:
            f.write("# mySymphosiyum recycle bin - Navidrome must not scan this folder\n")
    return root


def _rel(path):
    root = os.path.realpath(settings.music_dir)
    real = os.path.realpath(path)
    if not real.startswith(root + os.sep):
        raise TrashError("file is outside the music folder")
    return os.path.relpath(real, root)


def _move(src, dst):
    os.makedirs(os.path.dirname(dst), exist_ok=True)
    shutil.move(src, dst)


def _prune_empty(path, stop):
    """Remove empty folders left behind, up to (not including) `stop`."""
    d = os.path.dirname(path)
    stop = os.path.realpath(stop)
    while os.path.realpath(d).startswith(stop + os.sep):
        try:
            if os.listdir(d):
                break
            os.rmdir(d)
        except OSError:
            break
        d = os.path.dirname(d)


class Trash:
    def __init__(self, db, nd, tracker, songdrop, charts=None):
        self.db, self.nd, self.tracker, self.sd, self.charts = db, nd, tracker, songdrop, charts
        db.x(SCHEMA)
        self.lock = threading.Lock()
        self._stop = threading.Event()

    # ------------------------------------------------------------ delete
    def delete(self, song_ids):
        """Move each song to the bin. Returns {"deleted": [rows], "failed": [{id, error}]}."""
        done, failed = [], []
        with self.lock:
            for sid in dict.fromkeys(song_ids):
                try:
                    done.append(self._delete_one(sid))
                except (media.MediaError, TrashError, OSError) as e:
                    failed.append({"id": sid, "error": str(e)})
        if done:
            self.nd.start_scan_safe()
            self._forget_downloads([r["song_id"] for r in done])
        return {"deleted": done, "failed": failed}

    def _delete_one(self, sid):
        song, path = media.song_file(self.nd, sid)
        rel = _rel(path)
        t = now_ms()
        tid = self.db.x(
            "INSERT INTO trash(song_id, title, artist, album, cover_art, duration, rel_path, deleted_at) "
            "VALUES(?,?,?,?,?,?,?,?)",
            (sid, song.get("title"), song.get("artist"), song.get("album"), song.get("coverArt"),
             song.get("duration"), rel, t))
        dest_dir = os.path.join(_ensure_bin(), str(tid))
        try:
            _move(path, os.path.join(dest_dir, rel))
            base = os.path.splitext(path)[0]
            for ext in SIDECARS:
                if os.path.exists(base + ext):
                    _move(base + ext, os.path.join(dest_dir, os.path.splitext(rel)[0] + ext))
        except Exception:
            self.db.x("DELETE FROM trash WHERE id=?", (tid,))
            raise
        _prune_empty(path, settings.music_dir)
        log.info("moved %s to the recycle bin (#%s)", rel, tid)
        return self.row(tid)

    def _forget_downloads(self, song_ids):
        marks = ",".join("?" * len(song_ids))
        rows = self.db.q(f"SELECT id, video_id FROM downloads WHERE nd_song_id IN ({marks})", list(song_ids))
        for r in rows:
            self.db.x("UPDATE downloads SET status='deleted', updated_at=? WHERE id=?", (now_ms(), r["id"]))
        vids = [r["video_id"] for r in rows if r["video_id"]]
        if vids:
            try:
                self.sd.forget(vids)
            except Exception as e:
                log.info("Song Drop forget failed: %s", e)
        if self.charts is not None:
            self.charts.forget_songs(song_ids)

    # ------------------------------------------------------------ read / restore / purge
    def row(self, tid):
        r = self.db.one("SELECT * FROM trash WHERE id=?", (tid,))
        if r:
            r["expires_at"] = r["deleted_at"] + KEEP_DAYS * 86_400_000
        return r

    def list(self, limit=200):
        rows = self.db.q("SELECT * FROM trash WHERE restored_at IS NULL AND purged_at IS NULL "
                         "ORDER BY deleted_at DESC LIMIT ?", (int(limit),))
        for r in rows:
            r["expires_at"] = r["deleted_at"] + KEEP_DAYS * 86_400_000
        return rows

    def restore(self, tid):
        with self.lock:
            r = self.row(tid)
            if not r or r["restored_at"] or r["purged_at"]:
                raise TrashError("not in the recycle bin")
            src_dir = os.path.join(bin_root(), str(tid))
            src = os.path.join(src_dir, r["rel_path"])
            if not os.path.exists(src):
                raise TrashError("the file is no longer in the recycle bin")
            dest = os.path.join(settings.music_dir, r["rel_path"])
            base, ext = os.path.splitext(dest)
            n = 2
            while os.path.exists(dest):
                dest = f"{base} ({n}){ext}"
                n += 1
            _move(src, dest)
            for side in SIDECARS:
                s = os.path.splitext(src)[0] + side
                if os.path.exists(s):
                    _move(s, os.path.splitext(dest)[0] + side)
            shutil.rmtree(src_dir, ignore_errors=True)
            self.db.x("UPDATE trash SET restored_at=? WHERE id=?", (now_ms(), tid))
            self.db.x("UPDATE downloads SET status='scanning', progress='restored', updated_at=? "
                      "WHERE status='deleted' AND nd_song_id=?", (now_ms(), r["song_id"]))
        self.nd.start_scan_safe()
        log.info("restored %s (#%s)", r["rel_path"], tid)
        return self.row(tid)

    def run_forever(self, every_hours=6):
        def loop():
            while not self._stop.wait(60):
                try:
                    n = self.purge()
                    if n:
                        log.info("recycle bin: %d songs older than %d days deleted for good", n, KEEP_DAYS)
                except Exception as e:
                    log.warning("recycle bin purge failed: %s", e)
                self._stop.wait(every_hours * 3600)
        threading.Thread(target=loop, name="trash-purge", daemon=True).start()

    def stop(self):
        self._stop.set()

    def purge(self, tid=None, older_than_days=KEEP_DAYS):
        """Delete for good: one entry, or everything older than the keep period."""
        if tid is not None:
            rows = [self.row(tid)] if self.row(tid) else []
        else:
            cutoff = now_ms() - older_than_days * 86_400_000
            rows = self.db.q("SELECT * FROM trash WHERE restored_at IS NULL AND purged_at IS NULL AND deleted_at<?",
                             (cutoff,))
        n = 0
        for r in rows:
            if r["restored_at"] or r["purged_at"]:
                continue
            shutil.rmtree(os.path.join(bin_root(), str(r["id"])), ignore_errors=True)
            self.db.x("UPDATE trash SET purged_at=? WHERE id=?", (now_ms(), r["id"]))
            n += 1
        return n
