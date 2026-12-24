package com.hizvoice.grab

import java.net.HttpURLConnection
import java.net.URL

enum class UpdateKind { UP_TO_DATE, UPDATE_AVAILABLE, ERROR }
data class UpdateResult(val kind: UpdateKind, val message: String, val url: String? = null)

/**
 * Update check against the public Grab GitHub releases (V1.3 made
 * HIZVOICE/Grab public, so no token/sign-in is needed or asked for).
 * A failed check says so plainly — it never claims "up to date"
 * when GitHub could not be read.
 */
object UpdateCheck {
    const val RELEASES_API =
        "https://api.github.com/repos/HIZVOICE/Grab/releases/latest"

    fun check(currentVersion: String): UpdateResult {
        val conn = try {
            (URL(RELEASES_API).openConnection() as HttpURLConnection).apply {
                connectTimeout = 12000; readTimeout = 15000
                instanceFollowRedirects = false
                setRequestProperty("User-Agent", "Grab/$currentVersion")
                setRequestProperty("Accept", "application/vnd.github+json")
                setRequestProperty("X-GitHub-Api-Version", "2022-11-28")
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
                    "GitHub rate limit reached — try the update check again later. " +
                    "This does not mean you are up to date.")
                code == 404 -> UpdateResult(
                    UpdateKind.ERROR,
                    "No Grab release found on GitHub yet (HTTP 404). " +
                    "This does not mean you are up to date.")
                else -> UpdateResult(
                    UpdateKind.ERROR,
                    "Update check failed (HTTP $code). " +
                    "This does not mean you are up to date.")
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
