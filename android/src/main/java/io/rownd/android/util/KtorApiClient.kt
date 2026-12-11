package io.rownd.android.util

import android.content.pm.ApplicationInfo
import android.util.Log
import io.ktor.client.HttpClient
import io.ktor.client.engine.HttpClientEngine
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.plugins.HttpRequestRetry
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.UserAgent
import io.ktor.client.plugins.compression.ContentEncoding
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.plugins.defaultRequest
import io.ktor.client.plugins.logging.LogLevel
import io.ktor.client.plugins.logging.Logger
import io.ktor.client.plugins.logging.Logging
import io.ktor.client.plugins.resources.Resources
import io.ktor.http.ContentType
import io.ktor.http.contentType
import io.ktor.serialization.kotlinx.json.json
import kotlinx.serialization.json.Json
import javax.inject.Inject

private object CustomAndroidHttpLogger : Logger {
    private const val logTag = "Rownd.ApiClient"

    override fun log(message: String) {
        Log.d(logTag, redactSensitiveKeys(message))
    }
}

open class KtorApiClient(
    engine: HttpClientEngine,
    rowndContext: RowndContext,
    followRedirects: Boolean,
) {
    @Inject constructor(engine: HttpClientEngine, rowndContext: RowndContext) : this(engine, rowndContext, true)

    private val base = HttpClient(engine) {
        this.followRedirects = followRedirects
        val appFlags = rowndContext.config.applicationContext?.applicationInfo?.flags ?: 0
        val isDebuggableApp = (appFlags and ApplicationInfo.FLAG_DEBUGGABLE) != 0

        if (rowndContext.config.enableDebugMode && isDebuggableApp) {
            install(Logging) {
                level = LogLevel.HEADERS
                logger = CustomAndroidHttpLogger
                sanitizeHeader { header ->
                    header.equals("Authorization", ignoreCase = true) ||
                        header.equals("Cookie", ignoreCase = true) ||
                        header.equals("Set-Cookie", ignoreCase = true) ||
                        header.equals("st-access-token", ignoreCase = true) ||
                        header.equals("st-refresh-token", ignoreCase = true) ||
                        header.equals(RECONNECT_SESSION_HEADER, ignoreCase = true) ||
                        header.equals("front-token", ignoreCase = true) ||
                        header.equals("anti-csrf", ignoreCase = true)
                }
            }
        }
        install(UserAgent) {
            agent = Constants.DEFAULT_API_USER_AGENT
        }
        install(ContentNegotiation) {
            json(Json {
                prettyPrint = true
                isLenient = true
                ignoreUnknownKeys = true

            })
        }
        install(ContentEncoding)
        install(HttpRequestRetry) {
            retryOnExceptionOrServerErrors(maxRetries = rowndContext.config.defaultNumApiRetries)
            exponentialDelay(maxDelayMs = 3000L)
        }
        install(Resources)

        // Handle request timeouts
        install(HttpTimeout) {
            requestTimeoutMillis = rowndContext.config.defaultRequestTimeout
        }

        expectSuccess = true
//        HttpResponseValidator {
//            handleResponseExceptionWithRequest { exception, request ->
//                val clientException = exception as? ClientRequestException ?: return@handleResponseExceptionWithRequest
//                val exceptionResponse = clientException.response
//
//                try {
//                    val apiError =
//                        json.decodeFromString(APIError.serializer(), exceptionResponse.bodyAsText())
//                    throw apiError
//                } catch (ex: Exception) {
//                    throw exception
//                }
//            }
//        }

        defaultRequest {
            url(rowndContext.config.apiUrl)
            contentType(ContentType.Application.Json)
        }
    }

    open var client = base
}
