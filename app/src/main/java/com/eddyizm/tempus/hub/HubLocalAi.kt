package com.eddyizm.tempus.hub

import com.eddyizm.tempus.App
import com.eddyizm.tempus.subsonic.models.Child
import com.google.gson.Gson
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.concurrent.TimeUnit

/**
 * AI with a key stored in the app (Settings > Symphony Hub > AI fallback). Used only when the hub
 * cannot be reached, e.g. away from home without VPN. Results are limited to songs Navidrome
 * already has (downloading needs the hub anyway).
 */
object HubLocalAi {
    const val KEY_URL = "hub_ai_url"
    const val KEY_KEY = "hub_ai_key"
    const val KEY_MODEL = "hub_ai_model"

    private val prefs get() = App.getInstance().preferences
    private val http by lazy { OkHttpClient.Builder().readTimeout(90, TimeUnit.SECONDS).build() }
    private val gson = Gson()

    @JvmStatic
    fun isConfigured() = !prefs.getString(KEY_URL, null).isNullOrBlank() && !prefs.getString(KEY_KEY, null).isNullOrBlank()

    private const val SYSTEM = "You are a music expert who knows Tamil, Indian and international music, including film " +
        "soundtracks. Answer ONLY with valid JSON. Use real songs with their common title and main artist."

    fun playlist(prompt: String): AiResult {
        val (json, model) = chat("Build a playlist of 25 songs for: \"$prompt\". Answer as JSON: " +
            "{\"name\":\"short name\",\"songs\":[{\"title\":\"...\",\"artist\":\"...\"}]}")
        val songs = resolve(json)
        return AiResult(library = songs, name = json.get("name")?.asString, source = "local_ai", model = model)
    }

    fun similar(seeds: List<String>): AiResult {
        val (json, model) = chat("Suggest 25 songs similar to: ${seeds.joinToString("; ")}. Answer as JSON: " +
            "{\"songs\":[{\"title\":\"...\",\"artist\":\"...\"}]}")
        return AiResult(library = resolve(json), source = "local_ai", model = model)
    }

    private fun chat(user: String): Pair<JsonObject, String> {
        val url = prefs.getString(KEY_URL, "")!!.trim().trimEnd('/')
        val model = prefs.getString(KEY_MODEL, null)?.trim().takeUnless { it.isNullOrEmpty() } ?: "auto"
        val body = mapOf(
            "model" to model,
            "messages" to listOf(mapOf("role" to "system", "content" to SYSTEM), mapOf("role" to "user", "content" to user)),
            "max_tokens" to 3000,
            "response_format" to mapOf("type" to "json_object"),
        )
        val req = Request.Builder().url("$url/chat/completions")
            .header("Authorization", "Bearer " + prefs.getString(KEY_KEY, "")!!.trim())
            .post(gson.toJson(body).toRequestBody("application/json".toMediaType())).build()
        http.newCall(req).execute().use { resp ->
            val text = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) throw IllegalStateException("AI error ${resp.code}: ${text.take(160)}")
            val content = JsonParser.parseString(text).asJsonObject["choices"].asJsonArray[0].asJsonObject["message"]
                .asJsonObject["content"].asString
            val start = content.indexOf('{')
            val end = content.lastIndexOf('}')
            if (start < 0 || end <= start) throw IllegalStateException("AI did not answer with JSON")
            return JsonParser.parseString(content.substring(start, end + 1)).asJsonObject to model
        }
    }

    private fun norm(s: String?) = (s ?: "").lowercase().replace(Regex("\\(.*?\\)|\\[.*?\\]|masstamilan\\.\\w+"), "")
        .replace(Regex("[^a-z0-9]"), "")

    private fun resolve(json: JsonObject): List<LibSong> {
        val out = LinkedHashMap<String, LibSong>()
        json.getAsJsonArray("songs")?.forEach { el ->
            val o = el.asJsonObject
            val title = o["title"]?.asString ?: return@forEach
            val artist = o["artist"]?.asString.orEmpty()
            val hit: Child? = HubSongs.searchBlocking(title, 10).firstOrNull { c ->
                val t = norm(c.title)
                t.isNotEmpty() && (t == norm(title) || t.contains(norm(title))) &&
                    (artist.isBlank() || norm(c.artist).contains(norm(artist.split(",")[0])) || norm(c.album).isNotEmpty())
            }
            if (hit != null) out.putIfAbsent(hit.id, LibSong(hit.id, hit.title, hit.artist, hit.album, hit.albumId,
                hit.duration, hit.coverArtId))
        }
        return out.values.toList()
    }
}
