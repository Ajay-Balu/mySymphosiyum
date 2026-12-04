"""Listening history, sessions and stats.

The app sends one event each time a track stops playing. The hub decides:
  * counted  - heard at least half the song or 4 minutes (scrobble rule)
  * skipped  - user moved on before it counted
  * session  - consecutive plays from the same source (playlist, album...) with < 30 min gaps.
               A playlist/album session counts as ONE play of that playlist once it has
               >= 3 counted songs or >= 10 minutes of listening.
"""
from .config import settings
from .db import now_ms

SOURCE_TYPES = {"playlist", "album", "artist", "queue", "search", "ai", "radio", "chart", "favorites", "other"}


def is_counted(played_ms, duration_ms):
    if not duration_ms or duration_ms <= 0:
        return played_ms >= 30_000
    return played_ms >= min(duration_ms * settings.count_min_fraction, settings.count_max_ms)


def upsert_song(db, song):
    if not song or not song.get("id"):
        return
    t = now_ms()
    db.x(
        "INSERT INTO songs(id,title,artist,album,album_id,duration_ms,cover_art,first_seen,updated) "
        "VALUES(?,?,?,?,?,?,?,?,?) ON CONFLICT(id) DO UPDATE SET title=excluded.title, artist=excluded.artist, "
        "album=excluded.album, album_id=excluded.album_id, duration_ms=COALESCE(excluded.duration_ms, songs.duration_ms), "
        "cover_art=excluded.cover_art, updated=excluded.updated",
        (song["id"], song.get("title"), song.get("artist"), song.get("album"), song.get("album_id"),
         song.get("duration_ms"), song.get("cover_art"), t, t))


def _session_for(db, ev, ended_at):
    st, sid = ev.get("source_type") or "other", ev.get("source_id") or ""
    last = db.one("SELECT * FROM sessions ORDER BY ended_at DESC, id DESC LIMIT 1")
    started = ended_at - (ev.get("played_ms") or 0)
    if (last and last["source_type"] == st and (last["source_id"] or "") == sid
            and started - (last["ended_at"] or 0) <= settings.session_gap_ms):
        if ev.get("source_name") and not last["source_name"]:
            db.x("UPDATE sessions SET source_name=? WHERE id=?", (ev["source_name"], last["id"]))
        return last["id"]
    return db.x(
        "INSERT INTO sessions(source_type, source_id, source_name, track_count, started_at, ended_at) "
        "VALUES(?,?,?,?,?,?)", (st, sid, ev.get("source_name"), ev.get("track_count"), started, ended_at))


def record_play(db, ev):
    """ev: song{id,title,artist,album,album_id,duration_ms,cover_art}, played_ms, end_reason,
    source_type, source_id, source_name, track_count, ended_at (epoch ms, optional)."""
    song = ev["song"]
    upsert_song(db, song)
    ended_at = int(ev.get("ended_at") or now_ms())
    played = max(0, int(ev.get("played_ms") or 0))
    dur = song.get("duration_ms")
    counted = is_counted(played, dur)
    reason = ev.get("end_reason") or ("completed" if counted else "stopped")
    skipped = (not counted) and reason == "skipped"
    st = ev.get("source_type") or "other"
    if st not in SOURCE_TYPES:
        st = "other"
    ev = dict(ev, source_type=st)
    with db.lock:
        session_id = _session_for(db, ev, ended_at)
        pid = db.x(
            "INSERT INTO plays(song_id, started_at, ended_at, played_ms, duration_ms, counted, skipped, end_reason, "
            "source_type, source_id, session_id) VALUES(?,?,?,?,?,?,?,?,?,?,?)",
            (song["id"], ended_at - played, ended_at, played, dur, int(counted), int(skipped), reason,
             st, ev.get("source_id") or "", session_id))
        db.x(
            "UPDATE sessions SET ended_at=?, songs_played=songs_played+?, songs_skipped=songs_skipped+?, "
            "listened_ms=listened_ms+?, track_count=COALESCE(track_count, ?) WHERE id=?",
            (ended_at, int(counted), int(skipped), played, ev.get("track_count"), session_id))
        db.x(
            "UPDATE sessions SET counted=1 WHERE id=? AND counted=0 AND (songs_played>=? OR listened_ms>=?)",
            (session_id, settings.session_min_songs, settings.session_min_ms))
    return {"play_id": pid, "session_id": session_id, "counted": counted, "skipped": skipped}


# ------------------------------------------------------------------ queries
def song_history(db, limit=50, before=None, song_id=None):
    sql = ("SELECT p.id, p.song_id, p.started_at, p.ended_at, p.played_ms, p.duration_ms, p.counted, p.skipped, "
           "p.end_reason, p.source_type, p.source_id, s.title, s.artist, s.album, s.album_id, s.cover_art, "
           "se.source_name FROM plays p LEFT JOIN songs s ON s.id=p.song_id "
           "LEFT JOIN sessions se ON se.id=p.session_id")
    cond, args = [], []
    if before:
        cond.append("p.ended_at < ?")
        args.append(int(before))
    if song_id:
        cond.append("p.song_id = ?")
        args.append(song_id)
    if cond:
        sql += " WHERE " + " AND ".join(cond)
    sql += " ORDER BY p.ended_at DESC LIMIT ?"
    args.append(min(int(limit), 500))
    return db.q(sql, args)


def session_history(db, source_type=None, source_id=None, limit=50, before=None, counted_only=False):
    sql = "SELECT * FROM sessions"
    cond, args = [], []
    if source_type:
        cond.append("source_type=?")
        args.append(source_type)
    if source_id:
        cond.append("source_id=?")
        args.append(source_id)
    if before:
        cond.append("ended_at < ?")
        args.append(int(before))
    if counted_only:
        cond.append("counted=1")
    if cond:
        sql += " WHERE " + " AND ".join(cond)
    sql += " ORDER BY ended_at DESC LIMIT ?"
    args.append(min(int(limit), 500))
    rows = db.q(sql, args)
    for r in rows:
        tc = r.get("track_count")
        r["completion"] = round(min(1.0, r["songs_played"] / tc), 3) if tc else None
    return rows


def song_stats(db, ids):
    if not ids:
        return {}
    marks = ",".join("?" * len(ids))
    rows = db.q(
        f"SELECT song_id, SUM(counted) AS plays, SUM(skipped) AS skips, SUM(played_ms) AS listened_ms, "
        f"MAX(CASE WHEN counted=1 THEN ended_at END) AS last_played FROM plays WHERE song_id IN ({marks}) "
        f"GROUP BY song_id", list(ids))
    out = {i: {"plays": 0, "skips": 0, "listened_ms": 0, "last_played": None} for i in ids}
    for r in rows:
        out[r.pop("song_id")] = r
    return out


def source_stats(db, source_type, ids):
    if not ids:
        return {}
    marks = ",".join("?" * len(ids))
    rows = db.q(
        f"SELECT source_id, SUM(counted) AS plays, COUNT(*) AS sessions, SUM(listened_ms) AS listened_ms, "
        f"SUM(songs_played) AS songs_played, MAX(CASE WHEN counted=1 THEN ended_at END) AS last_played "
        f"FROM sessions WHERE source_type=? AND source_id IN ({marks}) GROUP BY source_id",
        [source_type, *ids])
    out = {i: {"plays": 0, "sessions": 0, "listened_ms": 0, "songs_played": 0, "last_played": None} for i in ids}
    for r in rows:
        out[r.pop("source_id")] = r
    return out


def top(db, kind="songs", days=30, limit=25):
    since = now_ms() - int(days) * 86_400_000 if days else 0
    if kind == "songs":
        return db.q(
            "SELECT p.song_id AS id, s.title, s.artist, s.album, s.cover_art, SUM(p.counted) AS plays, "
            "SUM(p.played_ms) AS listened_ms FROM plays p LEFT JOIN songs s ON s.id=p.song_id "
            "WHERE p.ended_at>=? GROUP BY p.song_id HAVING plays>0 ORDER BY plays DESC, listened_ms DESC LIMIT ?",
            (since, limit))
    st = {"playlists": "playlist", "albums": "album", "artists": "artist"}.get(kind, kind)
    return db.q(
        "SELECT source_id AS id, MAX(source_name) AS name, SUM(counted) AS plays, SUM(listened_ms) AS listened_ms "
        "FROM sessions WHERE source_type=? AND ended_at>=? GROUP BY source_id HAVING plays>0 "
        "ORDER BY plays DESC, listened_ms DESC LIMIT ?", (st, since, limit))
