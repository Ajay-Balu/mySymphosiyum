<p align="center">
  <img alt="mySymphosiyum" title="mySymphosiyum" src="mockup/svg/tempus-horizontal-banner.png" width="250">
</p>

<p align="center"><b>A personal Android music player for Navidrome, with downloads, history, lyrics, tag editing, song recognition and on-demand AI.</b></p>

<p align="center">
  <a href="https://www.gnu.org/licenses/gpl-3.0"><img src="https://img.shields.io/badge/license-GPL%20v3-2B6DBE.svg?style=flat"></a>
  <img src="https://img.shields.io/badge/platform-Android-3DDC84.svg?style=flat">
  <img src="https://img.shields.io/badge/server-Navidrome-0f6fde.svg?style=flat">
</p>

**mySymphosiyum** is a fork of [Tempus](https://github.com/eddyizm/tempus) (forked at v4.32.0) built for one home setup:
a [Navidrome](https://www.navidrome.org/) library, [Song Drop](#song-drop) for downloading new songs, and a small
companion service, **Symphony Hub**, that adds a song database, listening history and AI features on top of Navidrome.

[Usage guide](USAGE.md) · [Changelog](CHANGELOG.md) · [Symphony Hub](server/symphony-hub/README.md) · [Privacy](PRIVACY_POLICY.md)

---

## Features

### Find and download
- **Search the world, not just your library** – Search shows your Navidrome songs plus a "From YouTube Music" section. Tap the download icon and the song is fetched through Song Drop, Navidrome rescans, and you get a notification when it is ready to play.
- **Downloads screen** – Song Drop jobs with status (queued, downloading, scanning, available, failed) and retry.
- **Identify a song** – Record 10 seconds (in the app or from the home-screen widget); the hub tries Shazam, then AcoustID, then AudD. Results come as a notification with Play or Download. Offline, up to 10 recordings wait and are identified once the hub is reachable.

### AI, only when you ask
Works with any OpenAI-compatible API (first provider: FreeLLMAPI) with fallback models and providers. If the hub is unreachable the app can call an AI provider directly.
- **Ask AI for a playlist** – Describe a mood or occasion; get a named playlist, save it to Navidrome, download the songs you don't have.
- **Songs like this** – From a song, the now playing screen, a playlist or an album. Falls back to YouTube Music radio, Last.fm and Deezer when the AI is unavailable.
- **AI radio** – Keeps the queue going with library songs that fit what you are playing.
- **Explain my listening** – A short summary of your habits with suggestions.
- **Tag suggestions** – Cleans titles, artists and albums (removes site names such as "MassTamilan.com").

### Home charts
- Spotify-style rows at the top of Home: Tamil Top 50, Top India this week, International Top 50, Trending today, Your top this week, Most searched Tamil, Today's Tamil Top 50 (JioSaavn + YouTube Music, matched to your library).
- Songs you have play at once; the rest download with one tap. Full chart view with Play all, Shuffle and Download missing.

### Delete and stop
- Delete songs from the server (one, many via Select, or extra duplicate copies) into a 30-day recycle bin, with confirmation and Undo.
- Stop a download with ✕; remove a just-finished accidental download with 🗑.

### History and stats
- Play count per song (a play counts after half the song or 4 minutes; earlier "next" is a skip).
- Session-based play counts for playlists and albums (a session counts after 3 songs or 10 minutes).
- History screen: songs, playlists & albums, top lists. Play counts on playlist and album headers and in the song menu.

### Lyrics and metadata
- Download lyrics from LRCLIB (also from the empty lyrics page), preview them, and only write them into the file when you accept (synced lyrics also as a `.lrc` file).
- Edit tags (title, artist, album, album artist, year, genre, track number) – written into the file, journaled on the server, then Navidrome rescans.
- Duplicate finder.

### Player
- Queue: add to queue, play next, drag to reorder, swipe up on now playing to open the queue.
- Repeat (one/all), shuffle, favourites, ratings, playlists, gapless playback, ReplayGain, equalizer.
- Sleep timer by time, end of track, or **after N songs**.
- Now playing: song menu (⋮) at the top, output device icon (phone speaker, Bluetooth or headphones; tap for volume), full-screen lyrics with a mini player.
- Offline: pin playlists and albums to keep them synced on the phone.
- Android Auto and Chromecast (GitHub/`tempus` flavor).

Podcasts and internet radio from Tempus are hidden in this build; the app is music only.

---

## How it fits together

```
 Android app (this repo)  ──Subsonic API──▶  Navidrome :4533  ──▶  music library
          │
          └──X-Hub-Token──▶  Symphony Hub :8092  ──▶  Song Drop :8091 (yt-dlp downloads)
                                  │                ──▶  FreeLLMAPI / other OpenAI-compatible APIs
                                  │                ──▶  YouTube Music, MusicBrainz, Deezer, Last.fm, LRCLIB
                                  └── SQLite: plays, sessions, downloads, tag history
```

| Part | Where | What it does |
|---|---|---|
| Android app | `app/` | Tempus fork. Hub code lives in `app/src/main/java/com/eddyizm/tempus/hub/` |
| Symphony Hub | `server/symphony-hub/` | FastAPI + SQLite service. See its [README](server/symphony-hub/README.md) for every endpoint |
| Navidrome | your server | Library, streaming, playlists, favourites |
| <a id="song-drop"></a>Song Drop | your server | Existing YouTube Music downloader (not in this repo) |

---

## Setup

### 1. Symphony Hub
Run it next to Navidrome and Song Drop (Docker Compose). Start from
[`server/symphony-hub/compose-service.yml`](server/symphony-hub/compose-service.yml) and fill in:

- `HUB_TOKEN` – any long random string; the app sends it as `X-Hub-Token`
- `NAVIDROME_URL`, `NAVIDROME_USER`, `NAVIDROME_PASS` – an admin account
- `SONGDROP_URL`, `SONGDROP_ARCHIVE`, `MUSIC_DIR` (mounted read-write so tags and lyrics can be written)
- `AI_BASE_URL`, `AI_API_KEY`, `AI_MODELS` – optional `AI_FALLBACKS` (JSON list of more providers)
- Optional: `LASTFM_API_KEY`, `ACOUSTID_API_KEY`, `AUDD_API_TOKEN`

Check it with `GET /api/health`, or open `/docs` for the interactive API.

### 2. App
1. Install the APK and log in to Navidrome as usual.
2. ⋮ → **Settings** → **Symphony Hub**: enter the hub URL (default: your Navidrome host on port 8092) and token, then **Test connection**.
3. Optional: an AI URL, key and model for direct AI when the hub is offline.
4. Android Auto with a sideloaded build: in Android Auto's developer settings turn on **Unknown sources**.

---

## Building

Requirements: Android Studio's JDK (JBR 21) and the Android SDK.

```bash
# debug build of the GitHub flavor (Android Auto + Chromecast)
./gradlew assembleTempusDebug
# -> app/build/outputs/apk/tempus/debug/app-tempus-debug.apk  (id com.ajay.mysymphosiyum.debug)
```

On Windows, if Gradle fails with "Unable to establish loopback connection", set
`JAVA_TOOL_OPTIONS=-Djdk.net.unixdomain.tmpdir=C:\some\short\path`.

Hub tests:

```bash
cd server/symphony-hub
pip install -r requirements.txt pytest
python -m pytest -q        # needs ffmpeg
```

---

## Known limits
- AI features depend on the configured provider; free tiers have daily limits (the hub moves to the next model).
- AcoustID, AudD and Last.fm need their own API keys; without them those steps are skipped.
- Playlist import/export is not built yet.
- Built and tested for a single user on Android only.

---

## License and credits

mySymphosiyum is released under the [GNU General Public License v3.0](LICENSE), like the projects it builds on.

- [Tempus](https://github.com/eddyizm/tempus) by [eddyizm](https://github.com/eddyizm) and its [contributors](https://github.com/eddyizm/tempus/graphs/contributors) – the app this is forked from
- [Tempo](https://github.com/CappielloAntonio/tempo) by [CappielloAntonio](https://github.com/CappielloAntonio) – the original project Tempus forked
- [SeattleGuy](https://github.com/SeattleGuy) – the Tempus logo
- Data and services: Navidrome, YouTube Music (ytmusicapi), MusicBrainz, Deezer, Last.fm, LRCLIB, ShazamIO, AcoustID, AudD
