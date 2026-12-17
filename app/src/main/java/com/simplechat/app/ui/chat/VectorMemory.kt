package com.simplechat.app.ui.chat

import com.simplechat.app.data.ModelProfile
import com.simplechat.app.data.TokenEstimate
import com.simplechat.app.data.providerOrigin
import com.simplechat.app.net.ChatApi
import com.simplechat.app.net.ProviderKind
import com.simplechat.app.net.normalizeBaseUrl
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.concurrent.TimeUnit
import kotlin.math.sqrt

internal fun cosine(a: FloatArray, b: FloatArray): Double {
    require(a.isNotEmpty() && a.size == b.size)
    var dot = 0.0
    var aa = 0.0
    var bb = 0.0
    for (i in a.indices) {
        val x = a[i].toDouble()
        val y = b[i].toDouble()
        dot += x * y
        aa += x * x
        bb += y * y
    }
    return (dot / sqrt(aa * bb)).also { require(it.isFinite()) }
}

internal fun parseVectors(json: String, count: Int): List<FloatArray> {
    val rows = Json.parseToJsonElement(json).jsonObject.getValue("data").jsonArray
    require(rows.size == count)
    return rows.sortedBy { it.jsonObject.getValue("index").jsonPrimitive.int }.mapIndexed { i, row ->
        require(row.jsonObject.getValue("index").jsonPrimitive.int == i)
        row.jsonObject.getValue("embedding").jsonArray.map { it.jsonPrimitive.float }.toFloatArray()
            .also { cosine(it, it) }
    }.also { vectors -> require(vectors.all { it.size == vectors.first().size }) }
}

internal class VectorMemory {
    private val client by lazy {
        ChatApi.defaultClient().newBuilder().followRedirects(false).followSslRedirects(false)
            .callTimeout(15, TimeUnit.SECONDS).build()
    }
    // Per-view-model only. Never persist source text, API keys or embeddings in the archive.
    private val cache = object : LinkedHashMap<String, FloatArray>(64, .75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, FloatArray>?) = size > 512
    }

    suspend fun recall(
        profile: ModelProfile, model: String, history: List<UiMessage>, query: String, budget: Int,
    ): String = withContext(Dispatchers.IO) {
        val base = normalizeBaseUrl(profile.baseUrl.ifBlank {
            ProviderKind.entries.first { it.name == profile.providerId }.defaultBaseUrl
        })
        require(base.isNotBlank() && model.isNotBlank())
        val url = base.removeSuffix("/embeddings") + "/embeddings"
        fun embed(texts: List<String>): List<FloatArray> {
            val body = buildJsonObject {
                put("model", model)
                put("input", JsonArray(texts.map { JsonPrimitive(it) }))
            }
            val request = Request.Builder().url(url)
                .post(body.toString().toRequestBody("application/json".toMediaType()))
            if (profile.apiKey.isNotBlank()) request.header("Authorization", "Bearer " + profile.apiKey)
            if (profile.headers.origin != null && profile.headers.origin == providerOrigin(profile.providerId, base)) {
                profile.headers.values.forEach { (key, value) -> request.header(key, value) }
            }
            return client.newCall(request.build()).execute().use {
                check(it.isSuccessful)
                parseVectors(it.body!!.string(), texts.size)
            }
        }
        val partBudget = minOf(384, budget / 2)
        val question = embed(listOf(splitForSummary(query, 512).first())).single()
        val best = mutableListOf<Pair<Double, String>>()
        val pieces = history.asSequence().flatMap { message ->
            splitForSummary(ContextSummary.withoutInjectedMemory(message.content), partBudget)
                .filter { it.isNotBlank() }.map { "[${message.role.name}] $it" }
        }
        for (batch in pieces.chunked(12)) {
            ensureActive()
            val keys = batch.map { "${profile.id}\u0000$url\u0000$model\u0000$it" }
            val vectors = synchronized(cache) { keys.map { cache[it] }.toMutableList() }
            val missing = batch.indices.filter { vectors[it] == null }
            if (missing.isNotEmpty()) {
                val fresh = embed(missing.map { batch[it] })
                synchronized(cache) {
                    missing.forEachIndexed { j, i ->
                        vectors[i] = fresh[j]
                        cache[keys[i]] = fresh[j]
                    }
                }
            }
            batch.forEachIndexed { i, text ->
                val score = cosine(question, vectors[i]!!)
                if (score > 0 && best.none { it.second == text }) best += score to text
            }
            best.sortByDescending { it.first }
            while (best.size > 3) best.removeAt(best.lastIndex)
        }
        buildString {
            for ((_, text) in best) {
                if (TokenEstimate.of(toString() + text) <= budget) appendLine(text)
            }
        }
    }
}
