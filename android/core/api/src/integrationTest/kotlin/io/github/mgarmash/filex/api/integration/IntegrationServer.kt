package io.github.mgarmash.filex.api.integration

import io.github.mgarmash.filex.api.FilexClient
import java.util.concurrent.TimeUnit
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.junit.AssumptionViolatedException

/** Location and credentials of the disposable server started by scripts/filex-test-server.sh. */
class IntegrationServer private constructor(
    val baseUrl: String,
    val token: String,
    val adminPassword: String,
) {
    val http: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .build()

    fun client(token: String = this.token): FilexClient = FilexClient(
        FilexClient.Config(
            baseUrl = baseUrl,
            tokenProvider = { token },
            userAgent = "filex-android/integration-test (Android integration)",
            okHttp = http,
        ),
    )

    fun request(method: String, path: String, json: String? = null, bearer: String? = null): Pair<Int, String> {
        val body = json?.toRequestBody("application/json; charset=utf-8".toMediaType())
        val request = Request.Builder()
            .url(baseUrl + path)
            .method(method, body)
            .apply {
                if (bearer != null) header("Authorization", "Bearer $bearer")
            }
            .build()
        http.newCall(request).execute().use { response ->
            return response.code to response.body.string()
        }
    }

    companion object {
        private val LOCAL_HOSTS = setOf("127.0.0.1", "localhost")

        fun require(): IntegrationServer {
            val baseUrl = System.getenv("FILEX_IT_URL")
                ?: throw AssumptionViolatedException("FILEX_IT_URL is not set; start scripts/filex-test-server.sh")
            val parsed = baseUrl.toHttpUrlOrNull()
                ?: throw IllegalStateException("FILEX_IT_URL is not a valid HTTP URL")
            if (parsed.host !in LOCAL_HOSTS) {
                throw IllegalStateException("refusing to run integration tests against a non-local filex server")
            }
            val token = System.getenv("FILEX_IT_TOKEN")
                ?: throw IllegalStateException("FILEX_IT_TOKEN is not set; the disposable-server environment is incomplete")
            val adminPassword = System.getenv("FILEX_IT_ADMIN_PASSWORD")
                ?: throw IllegalStateException("FILEX_IT_ADMIN_PASSWORD is not set; the disposable-server environment is incomplete")
            return IntegrationServer(baseUrl, token, adminPassword)
        }
    }
}
