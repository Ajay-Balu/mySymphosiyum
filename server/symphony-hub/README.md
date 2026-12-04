# Symphony Hub (v0.3)

Companion service for the mySymphosiyum Android player. Runs in the `music` stack next to
Navidrome (4533) and Song Drop (8091), on port **8092**. All routes except `/api/health` need
`X-Hub-Token: <HUB_TOKEN>`. Interactive docs at `/docs`.

## API
| Area | Method + path | Purpose |
|---|---|---|
| Status | GET `/api/health`, `/api/status` | Liveness; versions, reachable services, AI models, recognition engines |
| Catalog | GET `/api/catalog/search?q=` | YouTube Music search with download `state` per song |
| | GET `/api/catalog/related?video_id=` or `?title=&artist=` | YouTube Music radio for a song |
| | GET `/api/catalog/info?title=&artist=` | Metadata candidates (MusicBrainz, Deezer, YouTube Music) |
| Downloads | POST `/api/downloads`, GET `/api/downloads`, POST `/api/downloads/{id}/retry` | Song Drop bridge; `scanning` → `available` once Navidrome has the song |
| History | POST `/api/plays`, `/api/plays/batch` | Play events from the app |
| | GET `/api/history/songs`, `/api/history/sessions` | Song plays; playlist/album sessions with completion |
| | GET `/api/stats/songs`, `/api/stats/sources`, `/api/stats/top`, `/api/taste` | Play counts, top lists, taste profile |
| AI (on demand) | POST `/api/ai/similar` | Songs like seed songs / a playlist / an album → `library` + downloadable `catalog` |
| | POST `/api/ai/playlist` | Prompt → named playlist |
| | POST `/api/ai/radio` | Next songs from the library for AI radio |
| | POST `/api/ai/stats`, `/api/ai/metadata/{song_id}` | Listening summary; tag fix suggestions |
| Files | GET/PUT `/api/tags/{song_id}` | Read/write tags in the file (journal in `data/tag-history.jsonl`) |
| | POST `/api/lyrics/{song_id}?save=true` | LRCLIB lyrics → embedded + `.lrc` sidecar, then Navidrome rescan |
| Home | GET `/api/home?limit=`, GET `/api/home/{shelf_id}` | Chart shelves (JioSaavn + YouTube Music + your top week) with library / download state per song |
| | POST `/api/home/download`, POST `/api/home/refresh` | Download a chart song via Song Drop (finds it on YouTube Music); force a refetch |
| Delete | POST `/api/library/delete` `{song_ids}`, DELETE `/api/songs/{id}` | Move songs (and `.lrc`) to `MUSIC_DIR/.symphony-recycle-bin/` (has `.ndignore`); Song Drop forgets their video ids |
| | GET `/api/trash`, POST `/api/trash/{id}/restore`, DELETE `/api/trash/{id}` | Recycle bin; entries older than 30 days are purged every 6 h |
| | POST `/api/downloads/{id}/cancel` | Stop a download (Song Drop kills yt-dlp and removes what it saved); for a finished one, move it to the recycle bin |
| Recognition | POST `/api/recognize` (multipart `file`) | ShazamIO → AcoustID → AudD, then library + YouTube Music matches |
| Library | GET `/api/library/duplicates`; POST `/api/playlists`, `/api/playlists/{id}/songs` | Duplicate finder; create/extend Navidrome playlists |

## Rules
- A song play counts after half the song or 4 minutes; leaving earlier with "next" is a skip.
- A session = consecutive plays from one source with < 30 min gaps; a playlist/album session counts as
  one play after 3 counted songs or 10 minutes.
- AI: providers/models tried in order (`AI_BASE_URL`/`AI_API_KEY`/`AI_MODELS`, then `AI_FALLBACKS`), JSON mode
  with low reasoning effort; if AI fails, "similar" falls back to YouTube Music radio / Last.fm / Deezer and
  radio falls back to similar + random library songs.
- The hub turns on Navidrome's "Report real path" for its own player so it can find files to tag.

## Config (compose environment)
`HUB_TOKEN`, `NAVIDROME_USER`/`NAVIDROME_PASS` (admin), `SONGDROP_URL`, `SONGDROP_ARCHIVE`, `MUSIC_DIR` (library,
read-write), `AI_BASE_URL`, `AI_API_KEY`, `AI_MODELS`, `AI_TIMEOUT`, optional `AI_FALLBACKS` (JSON),
`LASTFM_API_KEY`, `ACOUSTID_API_KEY`, `AUDD_API_TOKEN`. See `compose-service.yml`.

## Develop
```
pip install -r requirements.txt pytest
python -m pytest -q        # 44 tests, uses ffmpeg to make sample mp3/m4a/flac files
```
