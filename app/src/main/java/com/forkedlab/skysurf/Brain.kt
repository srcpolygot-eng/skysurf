package com.forkedlab.skysurf

import com.forkedlab.skysurf.core.LineBuffer
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

class BrainError(message: String) : Exception(message)

/**
 * Talks to Claude over the Messages API with streaming. Plain HTTP on purpose: no extra libraries to load at start,
 * and a line can be acted on the moment it arrives.
 */
class Brain(private val config: Config) {
    @Volatile private var live: HttpURLConnection? = null
    @Volatile var cancelled = false; private set

    class Reply(val text: String, val stop: String, val cached: Long, val input: Long, val output: Long, val written: Long = 0)

    fun begin() { cancelled = false }
    fun cancel() {
        cancelled = true
        val c = live
        Thread { runCatching { c?.disconnect() } }.start()
    }

    /** Opens the connection while the person is still talking, so the first request doesn't pay for the handshake. */
    fun warmUp() = Thread {
        runCatching {
            (URL("https://api.anthropic.com/").openConnection() as HttpURLConnection).run {
                requestMethod = "HEAD"; connectTimeout = 3000; readTimeout = 3000
                responseCode
                (errorStream ?: inputStream)?.use { it.readBytes() }
            }
        }
    }.start()

    private class Silent(e: Exception) : Exception(e)

    /** An answer normally starts within about a second. If nothing at all comes back, the connection is stuck, so ask once more on a new one. */
    fun ask(system: String, messages: JSONArray, onFirstText: () -> Unit, onLine: (String) -> Unit): Reply =
        try { once(system, messages, onFirstText, onLine, 6000) } catch (_: Silent) {
            try { once(system, messages, onFirstText, onLine, 12000) } catch (e: Silent) { throw BrainError("No connection to Claude (${e.cause?.javaClass?.simpleName}).") }
        }

    private fun once(system: String, messages: JSONArray, onFirstText: () -> Unit, onLine: (String) -> Unit, patience: Int): Reply {
        var answered = false
        val key = config.apiKey
        if (key.isEmpty()) throw BrainError("Add your Claude API key in the app first.")
        val model = config.model
        val body = JSONObject()
            .put("model", model)
            .put("max_tokens", 4096)
            .put("stream", true)
            // Speed first: each model's own way of switching thinking off.
            .put("thinking", JSONObject().put("type", if (model.startsWith("claude-sonnet")) "between_tools" else "disabled"))
            .put("output_config", JSONObject().put("effort", "low"))
            .put("system", JSONArray().put(JSONObject().put("type", "text").put("text", system)
                .put("cache_control", JSONObject().put("type", "ephemeral"))))
            .put("messages", messages)
        val c = URL("https://api.anthropic.com/v1/messages").openConnection() as HttpURLConnection
        live = c
        try {
            if (cancelled) throw BrainError("cancelled")
            c.requestMethod = "POST"; c.doOutput = true
            c.connectTimeout = 4000; c.readTimeout = patience
            c.setRequestProperty("content-type", "application/json")
            c.setRequestProperty("accept-encoding", "identity")
            c.setRequestProperty("x-api-key", key)
            c.setRequestProperty("anthropic-version", "2026-10-21")
            val bytes = body.toString().toByteArray(Charsets.UTF_8)
            c.setFixedLengthStreamingMode(bytes.size)
            c.outputStream.use { it.write(bytes) }
            val code = c.responseCode; answered = true
            if (code != 200) {
                val e = c.errorStream?.bufferedReader()?.use { it.readText() }.orEmpty()
                val msg = runCatching { JSONObject(e).getJSONObject("error").getString("message") }.getOrDefault("error $code")
                throw BrainError(msg.take(200))
            }
            val all = StringBuilder(256)
            var stop = ""; var first = true; var cached = 0L; var written = 0L; var input = 0L; var output = 0L
            val lines = LineBuffer { if (!cancelled) onLine(it) }
            java.io.BufferedReader(java.io.InputStreamReader(c.inputStream, Charsets.UTF_8), 8192).use { r ->
                while (!cancelled) {
                    val s = r.readLine() ?: break
                    if (!s.startsWith("data:")) continue
                    val d = JSONObject(s.substring(5))
                    when (d.optString("type")) {
                        "message_start" -> d.getJSONObject("message").optJSONObject("usage")?.let {
                            cached = it.optLong("cache_read_input_tokens"); written = it.optLong("cache_creation_input_tokens")
                            input = it.optLong("input_tokens") + it.optLong("cache_creation_input_tokens") + cached
                        }
                        "content_block_delta" -> {
                            val delta = d.getJSONObject("delta")
                            if (delta.optString("type") == "text_delta") {
                                if (first) { first = false; onFirstText() }
                                val t = delta.getString("text")
                                all.append(t); lines.add(t)
                            }
                        }
                        "message_delta" -> {
                            stop = d.getJSONObject("delta").optString("stop_reason")
                            output = d.optJSONObject("usage")?.optLong("output_tokens") ?: 0
                        }
                        "error" -> throw BrainError(d.optJSONObject("error")?.optString("message") ?: "stream error")
                        "message_stop" -> break
                    }
                }
            }
            // A half-written last line after the length limit could be a wrong action, so it is dropped.
            if (stop != "max_tokens" && stop != "refusal") lines.end()
            return Reply(all.toString(), if (cancelled) "cancelled" else stop, cached, input, output, written)
        } catch (e: java.io.IOException) {
            if (cancelled) return Reply("", "cancelled", 0, 0, 0)
            if (!answered) throw Silent(e)
            throw BrainError("No connection to Claude (${e.javaClass.simpleName}).")
        } finally { live = null }
    }
}
