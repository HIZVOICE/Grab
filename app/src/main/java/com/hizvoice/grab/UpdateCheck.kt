package com.hizvoice.grab

import java.net.HttpURLConnection
import java.net.URL

enum class UpdateKind { UP_TO_DATE, UPDATE_AVAILABLE, PRIVATE_REPO, ERROR }
data class UpdateResult(val kind: UpdateKind, val message: String, val url: String? = null)

/**
 * Update check against the Grab GitHub releases.
 *
 * Honest limit: HIZVOICE/Grab is a PRIVATE repo, so GitHub hides its
 * releases from unauthenticated requests (404). Without a token the
 * check can only say so plainly — it must never claim "up to date"
 * when it could not see the repo. If Hizvoice pastes a fine-grained
 * read-only token in Settings, the same check works for real. The
 * repo is never made public for this.
 */
object UpdateCheck {
    const val RELEASES_API =
        "https://api.github.com/repos/HIZVOICE/Grab/releases/latest"
    const val PRIVATE_MESSAGE =
        "Grab's repo is private, so GitHub will not show its releases " +
        "without sign-in. Update check needs a read-only GitHub token " +
        "(Settings) — or just install the newest direct-link build. " +
        "This does not mean you are up to date."

    fun check(currentVersion: String, token: String?): UpdateResult {
        val conn = try {
            (URL(RELEASES_API).openConnection() as HttpURLConnection).apply {
                connectTimeout = 12000; readTimeout = 15000
                instanceFollowRedirects = false
                setRequestProperty("User-Agent", "Grab/$currentVersion")
                setRequestProperty("Accept", "application/vnd.github+json")
                setRequestProperty("X-GitHub-Api-Version", "2022-11-28")
                if (!token.isNullOrBlank())
                    setRequestProperty("Authorization", "Bearer ${token.trim()}")
            }
        } catch (e: Exception) {
            return UpdateResult(UpdateKind.ERROR, "Update check failed: ${e.message}")
        }
        return try {
            val code = conn.responseCode
            val remaining = conn.getHeaderField("x-ratelimit-remaining")
            when {
                code == 200 -> evaluate(
                    conn.inputStream.bufferedReader().use { it.readText() },
                    currentVersion)
                code == 403 && remaining == "0" -> UpdateResult(
                    UpdateKind.ERROR,
                    "GitHub rate limit reached — try the update check again later.")
                code in setOf(401, 403, 404) && token.isNullOrBlank() ->
                    UpdateResult(UpdateKind.PRIVATE_REPO, PRIVATE_MESSAGE)
                code in setOf(401, 403) -> UpdateResult(
                    UpdateKind.ERROR,
                    "GitHub rejected the saved token (HTTP $code) — it may have " +
                    "expired or lack access to the private Grab repo.")
                code == 404 -> UpdateResult(
                    UpdateKind.ERROR,
                    "No Grab release found on GitHub yet (HTTP 404).")
                else -> UpdateResult(
                    UpdateKind.ERROR, "Update check failed (HTTP $code).")
            }
        } catch (e: Exception) {
            UpdateResult(UpdateKind.ERROR, "Update check failed: ${e.message}")
        } finally {
            conn.disconnect()
        }
    }

    /** Pure evaluation of a releases/latest body (unit-tested). */
    fun evaluate(body: String, currentVersion: String): UpdateResult {
        val tag = Regex(""""tag_name"\s*:\s*"([^"]+)"""")
            .find(body)?.groupValues?.get(1)
            ?: return UpdateResult(UpdateKind.ERROR,
                "GitHub answered but no release tag was in it.")
        val url = Regex(""""html_url"\s*:\s*"([^"]+)"""")
            .find(body)?.groupValues?.get(1)?.replace("\\/", "/")
        val latest = tag.trim().removePrefix("v").removePrefix("V")
        return if (compareVersions(latest, currentVersion) > 0)
            UpdateResult(UpdateKind.UPDATE_AVAILABLE,
                "Grab $latest is available (you have $currentVersion).", url)
        else
            UpdateResult(UpdateKind.UP_TO_DATE,
                "Grab $currentVersion is the newest release.", url)
    }

    /** Numeric dotted compare: "1.10" > "1.9", "v1.2" == "1.2.0". */
    fun compareVersions(a: String, b: String): Int {
        fun parts(v: String) = v.trim().removePrefix("v").removePrefix("V")
            .split('.').map { it.takeWhile { c -> c.isDigit() }.toIntOrNull() ?: 0 }
        val pa = parts(a); val pb = parts(b)
        for (i in 0 until maxOf(pa.size, pb.size)) {
            val d = (pa.getOrNull(i) ?: 0) - (pb.getOrNull(i) ?: 0)
            if (d != 0) return d
        }
        return 0
    }
}
