package com.owenqwen.serverSwitcher.pterodactyl

import com.google.gson.JsonParser
import com.owenqwen.serverSwitcher.config.PterodactylSettings
import org.slf4j.Logger
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.util.concurrent.CompletableFuture

enum class PowerState {
    RUNNING,
    OFFLINE,
    STARTING,
    STOPPING,
    UNKNOWN,
}

data class ServerResources(
    val state: PowerState,
    val suspended: Boolean,
)

class PterodactylException(message: String) : RuntimeException(message)

class PterodactylClient(
    private val settings: () -> PterodactylSettings,
    private val logger: Logger,
) : AutoCloseable {
    private val http: HttpClient = HttpClient.newBuilder()
        .connectTimeout(Duration.ofSeconds(10))
        .build()

    fun resources(serverId: String): CompletableFuture<ServerResources> {
        val request = request("/api/client/servers/$serverId/resources")
            .GET()
            .build()
        return send(request).thenApply { body ->
            val attributes = JsonParser.parseString(body)
                .asJsonObject
                .getAsJsonObject("attributes")
            val state = when (attributes?.get("current_state")?.asString?.lowercase()) {
                "running" -> PowerState.RUNNING
                "offline" -> PowerState.OFFLINE
                "starting" -> PowerState.STARTING
                "stopping" -> PowerState.STOPPING
                else -> PowerState.UNKNOWN
            }
            val suspended = attributes?.get("is_suspended")
                ?.takeUnless { it.isJsonNull }
                ?.asBoolean == true
            ServerResources(state, suspended)
        }
    }

    fun power(serverId: String, signal: String): CompletableFuture<Void> {
        val request = request("/api/client/servers/$serverId/power")
            .header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString("""{"signal":"$signal"}"""))
            .build()
        return send(request).thenAccept { }
    }

    override fun close() {
        http.close()
    }

    private fun request(path: String): HttpRequest.Builder {
        val current = settings()
        if (!current.enabled) {
            throw PterodactylException("Pterodactyl is not configured")
        }
        return HttpRequest.newBuilder()
            .uri(URI.create(current.normalizedUrl() + path))
            .timeout(Duration.ofSeconds(15))
            .header("Authorization", "Bearer ${current.apiKey}")
            .header("Accept", "Application/vnd.pterodactyl.v1+json")
    }

    private fun send(request: HttpRequest): CompletableFuture<String> {
        return http.sendAsync(request, HttpResponse.BodyHandlers.ofString()).thenApply { response ->
            if (response.statusCode() !in 200..299) {
                val snippet = response.body().take(200)
                logger.warn("Pterodactyl {} returned {}: {}", request.uri(), response.statusCode(), snippet)
                throw PterodactylException("Pterodactyl returned HTTP ${response.statusCode()}")
            }
            response.body().orEmpty()
        }
    }
}
