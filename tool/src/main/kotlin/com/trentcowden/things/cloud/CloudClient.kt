package com.trentcowden.things.cloud

import com.trentcowden.things.model.OfflineException
import com.trentcowden.things.model.RejectedException
import com.trentcowden.things.model.SyncException
import com.trentcowden.things.model.SlowDownException
import com.trentcowden.things.model.UnauthorizedException
import io.ktor.client.HttpClient
import io.ktor.client.engine.HttpClientEngine
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.parameter
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.http.encodeURLPathPart
import io.ktor.http.isSuccess
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import java.io.IOException
import java.util.Base64

/** The history key stopped working (e.g. the account was reset): sign in again. */
internal class HistoryKeyRejected : Exception()

/** Someone else committed first (409): catch up and try again. */
internal class CommitConflict : Exception()

/** One page of history: entries from the requested index on, how many there are in all, and the format version. */
internal data class ItemsPage(val items: List<JsonObject>, val total: Int, val schema: Int? = null)

/**
 * Things Cloud's HTTP API (cloud.culturedcode.com). It isn't public: this follows the
 * protocol as worked out by github.com/arthursoares/things-cloud-sdk, and introduces itself
 * as Things for Mac, as that SDK does. Signing in (email + password) gives the account's
 * history key; reading and writing history then take only that key.
 */
class CloudClient(engine: HttpClientEngine = OkHttp.create()) {
    private val json = Json { ignoreUnknownKeys = true }

    private val client = HttpClient(engine) {
        install(HttpTimeout) {
            connectTimeoutMillis = 15_000
            requestTimeoutMillis = 60_000
            socketTimeoutMillis = 60_000
        }
        expectSuccess = false
    }

    /** The account's history key. */
    internal suspend fun historyKey(email: String, password: String): String {
        val response = call {
            get("$ENDPOINT/version/1/account/${email.trim().encodeURLPathPart()}") {
                identify()
                header("Authorization", "Password $password")
            }
        }
        if (response.status == HttpStatusCode.Unauthorized || response.status == HttpStatusCode.NotFound) throw UnauthorizedException()
        check(response)
        val key = (json.parseToJsonElement(response.bodyAsText()).jsonObject["history-key"] as? JsonPrimitive)?.contentOrNull
        return key ?: throw SyncException("Things Cloud sent no history for this account.")
    }

    /** History entries from [start] on (the server decides how many per page). */
    internal suspend fun items(key: String, start: Int): ItemsPage {
        val response = call {
            get("$ENDPOINT/version/1/history/$key/items") {
                identify()
                parameter("start-index", start)
            }
        }
        checkKey(response)
        val body = json.parseToJsonElement(response.bodyAsText()).jsonObject
        val items = (body["items"] as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }
        val total = (body["current-item-index"] as? JsonPrimitive)?.intOrNull ?: (start + items.size)
        return ItemsPage(items, total, (body["schema"] as? JsonPrimitive)?.intOrNull)
    }

    /** Commits [items] on top of history entry [ancestor]; returns the new number of entries. */
    internal suspend fun commit(key: String, ancestor: Int, items: Map<String, JsonObject>): Int {
        val response = call {
            post("$ENDPOINT/version/1/history/$key/commit") {
                identify()
                parameter("ancestor-index", ancestor)
                parameter("_cnt", 1)
                header("Schema", "301")
                header("Push-Priority", "5")
                header("App-Id", APP_ID)
                header("App-Instance-Id", "0".repeat(63) + "-$APP_ID-" + "0".repeat(63))
                contentType(ContentType.Application.Json)
                setBody(JsonObject(items).toString())
            }
        }
        if (response.status == HttpStatusCode.Conflict) throw CommitConflict()
        slowDown(response)
        if (response.status.value in 400..499 && response.status != HttpStatusCode.Unauthorized &&
            response.status != HttpStatusCode.Forbidden && response.status != HttpStatusCode.NotFound
        ) {
            throw RejectedException("Things Cloud refused this change (${response.status.value}).")
        }
        checkKey(response)
        val body = json.parseToJsonElement(response.bodyAsText()).jsonObject
        return (body["server-head-index"] as? JsonPrimitive)?.intOrNull ?: (ancestor + 1)
    }

    private fun HttpRequestBuilder.identify() {
        header("User-Agent", USER_AGENT)
        header("Accept", "application/json")
        header("Accept-Charset", "UTF-8")
        header("Accept-Language", "en-US,en;q=0.9")
        header("Things-Client-Info", CLIENT_INFO)
    }

    private suspend fun checkKey(response: HttpResponse) {
        when (response.status) {
            HttpStatusCode.Unauthorized, HttpStatusCode.Forbidden, HttpStatusCode.NotFound -> throw HistoryKeyRejected()
        }
        check(response)
    }

    private fun check(response: HttpResponse) {
        slowDown(response)
        if (!response.status.isSuccess()) throw SyncException("Things Cloud error ${response.status.value}")
    }

    /** Things Cloud limits how fast requests come in (reads too): the change stays queued and goes next sync. */
    private fun slowDown(response: HttpResponse) {
        if (response.status == HttpStatusCode.TooManyRequests) throw SlowDownException()
    }

    private suspend fun call(block: suspend HttpClient.() -> HttpResponse): HttpResponse = try {
        client.block()
    } catch (e: IOException) {
        throw OfflineException(e)
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (e: Exception) {
        // Ktor's timeouts and unresolved hosts aren't all IOExceptions.
        if (e::class.simpleName?.contains("Timeout") == true || e.cause is IOException) throw OfflineException(e)
        throw e
    }

    private companion object {
        const val ENDPOINT = "https://cloud.culturedcode.com"
        const val APP_ID = "com.culturedcode.ThingsMac"
        const val USER_AGENT = "ThingsMac/32209501"
        val CLIENT_INFO: String = Base64.getEncoder().encodeToString(
            """{"dm":"MacBookPro18,3","lr":"US","nf":true,"nk":true,"nn":"ThingsMac","nv":"32209501","on":"macOS","ov":"15.7.3","pl":"en-US","ul":"en-Latn-US"}"""
                .toByteArray(),
        )
    }
}
