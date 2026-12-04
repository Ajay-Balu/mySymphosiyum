"""Thin HTTP clients for Song Drop and Navidrome (Subsonic API)."""
import hashlib
import secrets

import httpx

from .config import settings


class SongDrop:
    def __init__(self, base=None, client=None):
        self.base = (base or settings.songdrop_url).rstrip("/")
        self.http = client or httpx.Client(timeout=30)

    def search(self, q, kind="songs"):
        r = self.http.get(f"{self.base}/api/search", params={"q": q, "type": kind})
        r.raise_for_status()
        return r.json()

    def download(self, body):
        r = self.http.post(f"{self.base}/api/download", json=body)
        r.raise_for_status()
        return r.json()

    def jobs(self):
        r = self.http.get(f"{self.base}/api/jobs")
        r.raise_for_status()
        return r.json()

    def retry(self, job_id):
        r = self.http.post(f"{self.base}/api/retry", json={"id": job_id})
        r.raise_for_status()
        return r.json()

    def cancel(self, job_id):
        r = self.http.post(f"{self.base}/api/cancel", json={"id": job_id})
        r.raise_for_status()
        return r.json()

    def forget(self, video_ids):
        """Remove ids from Song Drop's archive so a deleted song can be downloaded again."""
        r = self.http.post(f"{self.base}/api/forget", json={"video_ids": list(video_ids)})
        r.raise_for_status()
        return r.json()

    def ping(self):
        try:
            return self.http.get(f"{self.base}/api/ping", timeout=5).status_code == 200
        except Exception:
            return False


class Navidrome:
    def __init__(self, base=None, user=None, password=None, client=None):
        self.base = (base or settings.navidrome_url).rstrip("/")
        self.user = user if user is not None else settings.navidrome_user
        self.password = password if password is not None else settings.navidrome_pass
        self.http = client or httpx.Client(timeout=30)

    def _params(self, **extra):
        salt = secrets.token_hex(6)
        token = hashlib.md5((self.password + salt).encode()).hexdigest()
        p = {"u": self.user, "t": token, "s": salt, "v": "1.16.1", "c": "symphony-hub", "f": "json"}
        p.update({k: v for k, v in extra.items() if v is not None})
        return p

    def call(self, endpoint, **params):
        r = self.http.get(f"{self.base}/rest/{endpoint}", params=self._params(**params))
        r.raise_for_status()
        body = r.json().get("subsonic-response", {})
        if body.get("status") != "ok":
            raise RuntimeError((body.get("error") or {}).get("message", "navidrome error"))
        return body

    def configured(self):
        return bool(self.user and self.password)

    def ping(self):
        try:
            self.call("ping")
            return True
        except Exception:
            return False

    def start_scan(self):
        return self.call("startScan").get("scanStatus", {})

    def search_songs(self, query, count=40, offset=0):
        body = self.call("search3", query=query, songCount=count, songOffset=offset, albumCount=0, artistCount=0)
        return (body.get("searchResult3") or {}).get("song") or []

    def start_scan_safe(self):
        try:
            return self.start_scan()
        except Exception:
            return None

    def get_song(self, song_id):
        return self.call("getSong", id=song_id).get("song")

    def ensure_real_paths(self):
        """Navidrome hides real file paths from Subsonic clients unless the player has 'Report real path'
        on. Turn it on for this hub's player through Navidrome's own API (admin login)."""
        r = self.http.post(f"{self.base}/auth/login", json={"username": self.user, "password": self.password})
        r.raise_for_status()
        h = {"x-nd-authorization": "Bearer " + r.json()["token"]}
        players = self.http.get(f"{self.base}/api/player", params={"_start": 0, "_end": 200}, headers=h).json()
        changed = 0
        for p in players:
            if p.get("client") == "symphony-hub" and not p.get("reportRealPath"):
                p["reportRealPath"] = True
                self.http.put(f"{self.base}/api/player/{p['id']}", json=p, headers=h).raise_for_status()
                changed += 1
        return changed

    def random_songs(self, size=50):
        return (self.call("getRandomSongs", size=size).get("randomSongs") or {}).get("song") or []

    def playlist_songs(self, playlist_id):
        pl = self.call("getPlaylist", id=playlist_id).get("playlist") or {}
        return pl.get("entry") or [], pl

    def album_songs(self, album_id):
        al = self.call("getAlbum", id=album_id).get("album") or {}
        return al.get("song") or [], al

    def create_playlist(self, name, song_ids):
        r = self.http.get(f"{self.base}/rest/createPlaylist",
                          params=list(self._params(name=name).items()) + [("songId", i) for i in song_ids])
        r.raise_for_status()
        body = r.json().get("subsonic-response", {})
        if body.get("status") != "ok":
            raise RuntimeError((body.get("error") or {}).get("message", "navidrome error"))
        return body.get("playlist") or {}

    def add_to_playlist(self, playlist_id, song_ids):
        r = self.http.get(f"{self.base}/rest/updatePlaylist",
                          params=list(self._params(playlistId=playlist_id).items()) + [("songIdToAdd", i) for i in song_ids])
        r.raise_for_status()
        body = r.json().get("subsonic-response", {})
        if body.get("status") != "ok":
            raise RuntimeError((body.get("error") or {}).get("message", "navidrome error"))
        return True
