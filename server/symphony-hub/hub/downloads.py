r"""Song Drop bridge: start downloads, follow the Song Drop job, then find the song in Navidrome.

Status flow:  queued -> downloading -> scanning -> available
                                   \-> failed
              queued/downloading -> cancelled (stopped from the app)
              available -> deleted (moved to the recycle bin) -> available (restored)
"scanning" = Song Drop finished, waiting for Navidrome to index the file. The tracker
triggers a Navidrome scan once, then looks the file up by path (or by title+artist when
Song Drop skipped it because it was already in the library).
"""
import logging
import os
import re
import threading
import time

from .config import settings
from .db import now_ms

log = logging.getLogger("hub.downloads")

FINAL = ("available", "failed", "cancelled", "deleted")
ACTIVE = ("queued", "downloading", "scanning")


def _norm(s):
    return re.sub(r"[^a-z0-9]+", "", (s or "").lower())


def read_archive(path=None):
    """Video ids Song Drop already downloaded (yt-dlp archive: 'youtube <id>' per line)."""
    path = path or settings.songdrop_archive
    ids = set()
    try:
        with open(path, encoding="utf-8") as f:
            for line in f:
                parts = line.split()
                if len(parts) == 2:
                    ids.add(parts[1])
    except OSError:
        pass
    return ids


def relative_to_library(path):
    root = settings.songdrop_music_root + "/"
    return path[len(root):] if path.startswith(root) else path.lstrip("/")


class DownloadTracker:
    def __init__(self, db, songdrop, navidrome):
        self.db, self.sd, self.nd = db, songdrop, navidrome
        self._stop = threading.Event()
        self._wake = threading.Event()
        self._thread = None
        self._scan_requested_at = 0

    # ------------------------------------------------------------ API helpers
    def row(self, did):
        return self.db.one("SELECT * FROM downloads WHERE id=?", (did,))

    def list(self, active_only=False, since=None, limit=100):
        sql, args = "SELECT * FROM downloads", []
        cond = []
        if active_only:
            cond.append("status IN ('queued','downloading','scanning')")
        if since:
            cond.append("updated_at > ?")
            args.append(int(since))
        if cond:
            sql += " WHERE " + " AND ".join(cond)
        sql += " ORDER BY id DESC LIMIT ?"
        args.append(int(limit))
        return self.db.q(sql, args)

    def latest_by_video(self, video_ids):
        """Most recent download row per video id (for search result badges)."""
        if not video_ids:
            return {}
        marks = ",".join("?" * len(video_ids))
        rows = self.db.q(
            f"SELECT * FROM downloads WHERE id IN (SELECT MAX(id) FROM downloads "
            f"WHERE video_id IN ({marks}) GROUP BY video_id)", list(video_ids))
        return {r["video_id"]: r for r in rows}

    def start(self, item):
        """item = a Song Drop search result of type 'song'."""
        vid = item["id"]
        existing = self.latest_by_video([vid]).get(vid)
        if existing and existing["status"] not in ("failed", "cancelled", "deleted"):
            return existing  # already queued, running or done
        body = {"type": "song", "id": vid, "title": item.get("title", ""), "artist": item.get("artist", ""),
                "album": item.get("album", ""), "album_id": item.get("album_id"), "music": item.get("music", True)}
        job = self.sd.download(body)
        t = now_ms()
        did = self.db.x(
            "INSERT INTO downloads(video_id, job_id, title, artist, album, thumb, status, created_at, updated_at) "
            "VALUES(?,?,?,?,?,?,?,?,?)",
            (vid, job.get("id"), item.get("title", ""), item.get("artist", ""), item.get("album", ""),
             item.get("thumb", ""), "queued", t, t))
        self._wake.set()
        return self.row(did)

    def cancel(self, did):
        """Stop a queued/running download. A song that already landed goes to the recycle bin instead."""
        r = self.row(did)
        if not r:
            return None
        if r["status"] in ("queued", "downloading", "scanning"):
            # Song Drop also takes back a file it finished saving moments ago.
            if r["job_id"]:
                try:
                    self.sd.cancel(r["job_id"])
                except Exception as e:
                    log.info("Song Drop cancel failed (%s); marking it stopped anyway", e)
            self._set(did, status="cancelled", progress="", error="")
            if r["status"] == "scanning":
                self._request_scan()
        return self.row(did)

    def retry(self, did):
        r = self.row(did)
        if not r:
            return None
        if r["job_id"]:
            try:
                self.sd.retry(r["job_id"])
            except Exception as e:  # job may have been cleared in Song Drop -> start a new one
                log.info("retry via Song Drop failed (%s), starting a new job", e)
                job = self.sd.download({"type": "song", "id": r["video_id"], "title": r["title"],
                                        "artist": r["artist"], "album": r["album"]})
                self.db.x("UPDATE downloads SET job_id=? WHERE id=?", (job.get("id"), did))
        self.db.x("UPDATE downloads SET status='queued', error='', progress='', updated_at=? WHERE id=?",
                  (now_ms(), did))
        self._wake.set()
        return self.row(did)

    # ------------------------------------------------------------ background loop
    def run_forever(self):
        self._thread = threading.Thread(target=self._loop, name="download-tracker", daemon=True)
        self._thread.start()

    def stop(self):
        self._stop.set()
        self._wake.set()

    def _loop(self):
        while not self._stop.is_set():
            try:
                self.tick()
            except Exception:
                log.exception("download tracker tick failed")
            self._wake.wait(settings.poll_seconds)
            self._wake.clear()

    def tick(self):
        active = self.db.q("SELECT * FROM downloads WHERE status IN ('queued','downloading','scanning')")
        if not active:
            return
        jobs = {}
        if any(r["status"] in ("queued", "downloading") for r in active):
            jobs = {j["id"]: j for j in self.sd.jobs()}
        for r in active:
            if r["status"] in ("queued", "downloading"):
                self._follow_job(r, jobs.get(r["job_id"]))
            elif r["status"] == "scanning":
                self._link(r)

    def _set(self, did, **cols):
        cols["updated_at"] = now_ms()
        sets = ", ".join(f"{k}=?" for k in cols)
        self.db.x(f"UPDATE downloads SET {sets} WHERE id=?", (*cols.values(), did))

    def _follow_job(self, r, job):
        if job is None:
            # Song Drop only lists its last 60 jobs; give it a while before giving up.
            if now_ms() - (r["created_at"] or 0) > 30 * 60_000:
                self._set(r["id"], status="failed", error="job no longer listed in Song Drop")
            return
        st = job.get("status")
        if st == "queued":
            return
        if st == "running":
            if r["status"] != "downloading" or r["progress"] != job.get("progress", ""):
                self._set(r["id"], status="downloading", progress=job.get("progress", "")[:200])
            return
        if st == "cancelled":
            self._set(r["id"], status="cancelled", progress="", error="")
            return
        if st == "failed":
            self._set(r["id"], status="failed", error=(job.get("error") or "download failed")[:500])
            return
        if st == "done":
            files = job.get("files") or []
            path = relative_to_library(files[0]) if files else None
            if not files and not job.get("skipped"):
                self._set(r["id"], status="failed", error=job.get("error") or "nothing was downloaded")
                return
            self._set(r["id"], status="scanning", progress="waiting for Navidrome", file_path=path)
            self._request_scan()

    def _request_scan(self):
        if not self.nd.configured():
            return
        if time.time() - self._scan_requested_at < 20:
            return
        try:
            self.nd.start_scan()
            self._scan_requested_at = time.time()
        except Exception as e:
            log.warning("Navidrome startScan failed: %s", e)

    def _link(self, r):
        song = None
        if self.nd.configured():
            try:
                song = self.find_in_navidrome(r)
            except Exception as e:
                log.warning("Navidrome lookup failed: %s", e)
        if song:
            self._set(r["id"], status="available", nd_song_id=song["id"], progress="", done_at=now_ms())
            return
        waited = now_ms() - (r["updated_at"] or now_ms())
        if waited > settings.link_timeout_seconds * 1000 or not self.nd.configured():
            # The file is on disk; Navidrome just has not shown it to us. Still "available".
            self._set(r["id"], status="available", progress="", done_at=now_ms(),
                      error="downloaded, but not found in Navidrome yet")
        else:
            self._request_scan()

    def find_in_navidrome(self, r):
        candidates = self.nd.search_songs(r["title"] or "", count=50)
        if r["file_path"]:
            want = r["file_path"].replace("\\", "/").lower()
            want_tail = "/".join(want.split("/")[-3:])
            for s in candidates:
                p = (s.get("path") or "").replace("\\", "/").lower()
                if p == want or p.endswith(want_tail):
                    return s
        # Already in library (Song Drop skipped it) or path differs: match on title + artist
        t, a = _norm(r["title"]), _norm((r["artist"] or "").split(",")[0])
        for s in candidates:
            if _norm(s.get("title")) == t and (not a or a in _norm(s.get("artist"))):
                return s
        if not r["file_path"]:
            for s in candidates:
                if _norm(s.get("title")) == t:
                    return s
        return None


def annotate_results(results, tracker, archive_ids):
    """Add `state` to Song Drop search results: new | queued | downloading | scanning | available | failed | in_library."""
    vids = [x["id"] for x in results if x.get("type") == "song"]
    rows = tracker.latest_by_video(vids)
    out = []
    for x in results:
        x = dict(x)
        if x.get("type") == "song":
            r = rows.get(x["id"])
            if r and r["status"] in ("cancelled", "deleted"):
                x["state"] = "new"     # stopped or deleted: can be downloaded again
            elif r:
                x["state"] = r["status"]
                x["download_id"] = r["id"]
                x["nd_song_id"] = r["nd_song_id"]
            elif x["id"] in archive_ids:
                x["state"] = "in_library"
            else:
                x["state"] = "new"
        out.append(x)
    return out


def ensure_dir(path):
    os.makedirs(path, exist_ok=True)
