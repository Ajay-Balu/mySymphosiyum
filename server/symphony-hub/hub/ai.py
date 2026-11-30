"""AI gateway: OpenAI-compatible chat across providers/models with fallback, JSON answers only.

Only ever called when the user taps an AI action in the app (on demand).
"""
import json
import logging
import re
import time

import httpx

from .config import settings

log = logging.getLogger("hub.ai")


class AIUnavailable(RuntimeError):
    pass


def extract_json(text):
    """Pull the first JSON object/array out of a model answer (handles ``` fences and <think> blocks)."""
    if text is None:
        raise ValueError("empty answer")
    text = re.sub(r"<think>.*?</think>", "", text, flags=re.S).strip()
    fence = re.search(r"```(?:json)?\s*(.*?)```", text, flags=re.S)
    if fence:
        text = fence.group(1).strip()
    try:
        return json.loads(text)
    except ValueError:
        pass
    starts = [i for i in (text.find("{"), text.find("[")) if i >= 0]
    if not starts:
        raise ValueError("no JSON in answer")
    start = min(starts)
    opener = text[start]
    closer = "}" if opener == "{" else "]"
    depth, in_str, esc = 0, False, False
    for i in range(start, len(text)):
        c = text[i]
        if in_str:
            if esc:
                esc = False
            elif c == "\\":
                esc = True
            elif c == '"':
                in_str = False
            continue
        if c == '"':
            in_str = True
        elif c == opener:
            depth += 1
        elif c == closer:
            depth -= 1
            if depth == 0:
                return json.loads(text[start:i + 1])
    raise ValueError("unterminated JSON in answer")


class AIGateway:
    def __init__(self, providers=None, client=None, timeout=None):
        self.providers = providers if providers is not None else settings.ai_providers
        self.http = client or httpx.Client()
        self.timeout = timeout or settings.ai_timeout
        # Remember which model answered last so it is tried first next time.
        self._preferred = None

    def configured(self):
        return bool(self.providers)

    def _candidates(self):
        out = [(p, m) for p in self.providers for m in p["models"]]
        if self._preferred in out:
            out.remove(self._preferred)
            out.insert(0, self._preferred)
        return out

    def chat_json(self, system, user, max_tokens=2500, temperature=0.7):
        """Returns (parsed_json, "provider/model"). Tries every provider/model until one gives valid JSON."""
        if not self.providers:
            raise AIUnavailable("No AI provider configured on the hub")
        errors = []
        for provider, model in self._candidates():
            t = time.time()
            try:
                headers = {"Content-Type": "application/json"}
                if provider.get("api_key"):
                    headers["Authorization"] = "Bearer " + provider["api_key"]
                body = {
                    "model": model,
                    "messages": [{"role": "system", "content": system}, {"role": "user", "content": user}],
                    "max_tokens": max_tokens,
                    "temperature": temperature,
                    # JSON mode + short reasoning: reasoning models (gpt-oss) otherwise spend the whole
                    # token budget thinking and never write the answer.
                    "response_format": {"type": "json_object"},
                    "reasoning_effort": "low",
                }
                r = self.http.post(provider["base_url"] + "/chat/completions", json=body, headers=headers,
                                   timeout=self.timeout)
                if r.status_code == 400:  # provider does not know the extra fields - plain request
                    for k in ("response_format", "reasoning_effort"):
                        body.pop(k, None)
                    r = self.http.post(provider["base_url"] + "/chat/completions", json=body, headers=headers,
                                       timeout=self.timeout)
                if r.status_code >= 400:
                    raise RuntimeError(f"HTTP {r.status_code}: {r.text[:200]}")
                data = r.json()
                msg = (data.get("choices") or [{}])[0].get("message") or {}
                content = msg.get("content") or msg.get("reasoning_content") or ""
                parsed = extract_json(content)
                self._preferred = (provider, model)
                log.info("AI answer from %s/%s in %.1fs", provider["name"], model, time.time() - t)
                return parsed, f"{provider['name']}/{data.get('model') or model}"
            except Exception as e:  # try the next model
                errors.append(f"{provider['name']}/{model}: {e}")
                log.warning("AI %s/%s failed after %.1fs: %s", provider["name"], model, time.time() - t, e)
        raise AIUnavailable("All AI providers failed: " + " | ".join(errors)[:600])


# ---------------------------------------------------------------- prompts
SYSTEM_MUSIC = (
    "You are a music expert who knows Tamil, Indian and international music very well, including film "
    "soundtracks. You answer ONLY with valid JSON, no prose, no markdown. Use real songs that exist; "
    "use the song's common title and main artist (for film songs the composer or lead singer)."
)


def taste_text(taste):
    if not taste:
        return "No listening history yet."
    parts = []
    if taste.get("top_artists"):
        parts.append("Favourite artists: " + ", ".join(a["artist"] for a in taste["top_artists"][:12]))
    if taste.get("top_songs"):
        parts.append("Most played: " + "; ".join(f"{s['title']} - {s['artist']}" for s in taste["top_songs"][:12]))
    if taste.get("skipped_often"):
        parts.append("Often skipped: " + "; ".join(f"{s['title']} - {s['artist']}" for s in taste["skipped_often"][:6]))
    return "\n".join(parts) or "No listening history yet."


def songs_text(songs, limit=60):
    return "\n".join(f"- {s.get('title')} - {s.get('artist')}" for s in songs[:limit])


def similar_prompt(seeds, count, taste, library_sample):
    return (
        f"Suggest {count} songs similar in mood, era, language and style to these seed songs:\n"
        f"{songs_text(seeds, 20)}\n\nListener taste:\n{taste_text(taste)}\n\n"
        f"Some songs already in the listener's library (prefer these when they fit, but include new ones too):\n"
        f"{songs_text(library_sample, 80)}\n\n"
        "Do not repeat the seed songs. Answer as JSON: "
        '{"songs":[{"title":"...","artist":"...","reason":"few words"}]}'
    )


def playlist_prompt(prompt, count, taste, library_sample):
    return (
        f"Build a playlist of {count} songs for this request: \"{prompt}\"\n\n"
        f"Listener taste:\n{taste_text(taste)}\n\n"
        f"Songs in the listener's library (use these where they fit the request):\n{songs_text(library_sample, 120)}\n\n"
        'Answer as JSON: {"name":"short playlist name","description":"one line",'
        '"songs":[{"title":"...","artist":"..."}]}'
    )


def radio_prompt(recent, count, library_sample):
    return (
        f"The listener just played these songs:\n{songs_text(recent, 10)}\n\n"
        f"Pick the {count} best songs to play next FROM THIS LIBRARY LIST ONLY, keeping the mood flowing:\n"
        f"{songs_text(library_sample, 150)}\n\n"
        'Answer as JSON: {"songs":[{"title":"...","artist":"..."}]}'
    )


def stats_prompt(stats):
    return (
        "Here are a listener's music stats as JSON. Write a short, friendly summary of their listening habits "
        "(3-6 bullet points: favourites, patterns, skips, playlists) and 3 concrete suggestions.\n"
        f"{json.dumps(stats)[:6000]}\n\n"
        'Answer as JSON: {"summary":["..."],"suggestions":["..."]}'
    )


def metadata_prompt(current, candidates):
    return (
        "A music file has these tags:\n"
        f"{json.dumps(current, ensure_ascii=False)}\n\n"
        "Candidate metadata from MusicBrainz/Deezer (may be empty or wrong):\n"
        f"{json.dumps(candidates, ensure_ascii=False)[:5000]}\n\n"
        "Suggest corrected tags. Remove website names like 'MassTamilan.com', '[Masstamilan.in]' or "
        "'- MassTamilan.org' from every field, fix capitalisation, keep the original language. For Indian film "
        "songs: album = film name, album artist = music composer. Only include fields you are confident about. "
        'Answer as JSON: {"title":"","artist":"","album":"","albumartist":"","date":"","genre":"",'
        '"tracknumber":"","reason":"what you changed"}'
    )
