package eu.kanade.tachiyomi.source.ecosystem

fun interface SourceRepositoryJsEvaluator {
    suspend fun evaluate(baseUrl: String?, script: String, timeoutMs: Long): String?
}
