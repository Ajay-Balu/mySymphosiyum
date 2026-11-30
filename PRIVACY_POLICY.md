# Privacy Policy for mySymphosiyum

**Last updated:** 2026-11-30

mySymphosiyum is a personal, open-source (GPL-3.0) fork of [Tempus](https://github.com/eddyizm/tempus). It is not published on any app store and has no developer-run servers. Everything it talks to is either your own server or a service you configure.

## 1. Summary
* **No analytics, ads or tracking SDKs** in the app.
* **Your data stays on your servers:** Navidrome holds your library; Symphony Hub (your own service) holds listening history, play counts, download records and the tag-change log in a local SQLite database.
* **Some features call outside services**, listed below. They only run when you use that feature, and AI features only run when you tap them.

## 2. What the app handles

| Data | Where it goes | Why |
|---|---|---|
| Navidrome login | Your Navidrome server | Browse and stream |
| Plays, skips, play sessions | Your Symphony Hub | History and play counts (turn off with **Send listening history**) |
| Hub token, AI fallback key | Stored on the phone | Talk to your hub / AI provider |
| 10 seconds of microphone audio | Your Symphony Hub, then recognition services | **Identify a song** only; the clip is not kept |

**Permissions:** Microphone (Identify a song only), Notifications (download alerts), Network, and the media/foreground-service permissions Tempus already uses for playback.

## 3. Outside services used by Symphony Hub
These receive only what the feature needs. Each has its own privacy policy.

| Service | Receives | Used for |
|---|---|---|
| AI provider(s) you configure (e.g. FreeLLMAPI and the models behind it, or any OpenAI-compatible API) | Your prompt, song titles/artists, and for **Explain my listening** your listening stats (top artists, songs, skips, playlists, hours) | AI playlists, similar songs, AI radio, listening summary, tag suggestions |
| YouTube Music (via ytmusicapi), Song Drop / yt-dlp | Search terms, song ids | Catalog search and downloads |
| MusicBrainz, Deezer, Last.fm | Song title and artist | Metadata and similar songs |
| LRCLIB | Song title, artist, album, duration | Lyrics |
| Shazam (via ShazamIO), AcoustID, AudD | Audio clip or its fingerprint | Song recognition |

If the hub is offline and you set an **AI fallback** in the app, the app sends the prompt and song names directly to that provider.

## 4. Platform services
The GitHub (`tempus`) flavor includes Google Cast and Android Auto support, which use Google Play Services on the phone. Their data handling is covered by Google's privacy policy.

## 5. Source code
* This fork: https://github.com/Ajay-Balu/mySymphosiyum
* Upstream: https://github.com/eddyizm/tempus
