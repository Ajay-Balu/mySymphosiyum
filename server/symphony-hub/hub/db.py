"""SQLite storage: the song DB (history, sessions, downloads). One file, WAL mode."""
import os
import sqlite3
import threading
import time

SCHEMA = """
CREATE TABLE IF NOT EXISTS meta (k TEXT PRIMARY KEY, v TEXT);

-- Songs we have seen (from Navidrome ids sent by the app or found after a download)
CREATE TABLE IF NOT EXISTS songs (
    id          TEXT PRIMARY KEY,          -- Navidrome song id
    title       TEXT, artist TEXT, album TEXT, album_id TEXT,
    duration_ms INTEGER, cover_art TEXT,
    first_seen  INTEGER, updated INTEGER
);

-- Every time a song stopped playing (one row per track played)
CREATE TABLE IF NOT EXISTS plays (
    id          INTEGER PRIMARY KEY AUTOINCREMENT,
    song_id     TEXT NOT NULL,
    started_at  INTEGER NOT NULL,          -- epoch ms
    ended_at    INTEGER NOT NULL,
    played_ms   INTEGER NOT NULL,
    duration_ms INTEGER,
    counted     INTEGER NOT NULL,          -- 1 = counts as a play (scrobble rule)
    skipped     INTEGER NOT NULL,          -- 1 = user skipped before it counted
    end_reason  TEXT,                      -- completed | skipped | stopped
    source_type TEXT,                      -- playlist | album | artist | queue | search | ai | radio | other
    source_id   TEXT,
    session_id  INTEGER
);
CREATE INDEX IF NOT EXISTS plays_song ON plays(song_id, ended_at);
CREATE INDEX IF NOT EXISTS plays_time ON plays(ended_at);

-- Listening sessions: consecutive plays from the same source
CREATE TABLE IF NOT EXISTS sessions (
    id            INTEGER PRIMARY KEY AUTOINCREMENT,
    source_type   TEXT, source_id TEXT, source_name TEXT,
    track_count   INTEGER,                 -- size of the playlist/album when started (if known)
    started_at    INTEGER, ended_at INTEGER,
    songs_played  INTEGER DEFAULT 0,       -- counted plays
    songs_skipped INTEGER DEFAULT 0,
    listened_ms   INTEGER DEFAULT 0,
    counted       INTEGER DEFAULT 0        -- 1 = counts as a play of the playlist/album
);
CREATE INDEX IF NOT EXISTS sessions_src ON sessions(source_type, source_id, ended_at);

-- Song Drop downloads started from the app
CREATE TABLE IF NOT EXISTS downloads (
    id          INTEGER PRIMARY KEY AUTOINCREMENT,
    video_id    TEXT NOT NULL,
    job_id      TEXT,
    title TEXT, artist TEXT, album TEXT, thumb TEXT,
    status      TEXT NOT NULL,             -- queued | downloading | scanning | available | failed
    progress    TEXT DEFAULT '',
    error       TEXT DEFAULT '',
    file_path   TEXT,                      -- path relative to the Navidrome library root
    nd_song_id  TEXT,
    created_at  INTEGER, updated_at INTEGER, done_at INTEGER
);
CREATE INDEX IF NOT EXISTS downloads_video ON downloads(video_id);
CREATE INDEX IF NOT EXISTS downloads_status ON downloads(status);
"""


def now_ms():
    return int(time.time() * 1000)


class DB:
    def __init__(self, path):
        d = os.path.dirname(path)
        if d:
            os.makedirs(d, exist_ok=True)
        self.lock = threading.RLock()
        self.conn = sqlite3.connect(path, check_same_thread=False, isolation_level=None)
        self.conn.row_factory = sqlite3.Row
        self.conn.execute("PRAGMA journal_mode=WAL")
        self.conn.execute("PRAGMA foreign_keys=ON")
        self.conn.executescript(SCHEMA)

    def q(self, sql, args=()):
        with self.lock:
            return [dict(r) for r in self.conn.execute(sql, args).fetchall()]

    def one(self, sql, args=()):
        rows = self.q(sql, args)
        return rows[0] if rows else None

    def x(self, sql, args=()):
        with self.lock:
            cur = self.conn.execute(sql, args)
            return cur.lastrowid

    def close(self):
        with self.lock:
            self.conn.close()
