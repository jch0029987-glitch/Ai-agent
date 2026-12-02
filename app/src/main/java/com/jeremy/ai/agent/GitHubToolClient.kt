package com.jeremy.ai.agent

import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.Base64

object GitHubTokenStore {
    private const val PREFS_NAME = "github_agent_prefs"
    private const val KEY_TOKEN = "github_token"
    private const val KEY_WATCHED_REPOS = "watched_github_repos"
    private const val KEY_ALERT_CHAT_ID = "github_alert_chat_id"
    private const val KEY_ALERT_BOT_TOKEN = "github_alert_bot_token"
    private const val KEY_LAST_FAILED_RUN_PREFIX = "last_failed_run_"

    @Volatile
    private var cachedToken: String? = null

    fun prefs(context: Context): SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun load(context: Context): String {
        val saved = prefs(context).getString(KEY_TOKEN, "").orEmpty().trim()
        cachedToken = saved
        return saved
    }

    fun save(context: Context, token: String): String {
        val cleaned = token.trim()
        prefs(context).edit { putString(KEY_TOKEN, cleaned) }
        cachedToken = cleaned
        return cleaned
    }

    fun clear(context: Context) {
        prefs(context).edit { remove(KEY_TOKEN) }
        cachedToken = ""
    }

    fun resolveToken(): String {
        val memoryToken = cachedToken.orEmpty().trim()
        if (memoryToken.isNotEmpty()) return memoryToken
        return runCatching { BuildConfig.GITHUB_TOKEN }.getOrDefault("").trim()
    }

    fun hasToken(): Boolean = resolveToken().isNotEmpty()

    fun setWatchedRepos(context: Context, repos: List<String>) {
        val cleaned = repos.map { it.trim() }.filter { it.contains("/") }.distinct()
        prefs(context).edit { putString(KEY_WATCHED_REPOS, cleaned.joinToString(",")) }
    }

    fun getWatchedRepos(context: Context): List<String> {
        return prefs(context).getString(KEY_WATCHED_REPOS, "")
            .orEmpty()
            .split(",")
            .map { it.trim() }
            .filter { it.contains("/") }
    }

    fun saveAlertTarget(context: Context, chatId: Long, botToken: String) {
        prefs(context).edit {
            if (chatId != 0L) putLong(KEY_ALERT_CHAT_ID, chatId)
            if (botToken.isNotBlank()) putString(KEY_ALERT_BOT_TOKEN, botToken.trim())
        }
    }

    fun getAlertChatId(context: Context): Long = prefs(context).getLong(KEY_ALERT_CHAT_ID, 0L)

    fun getAlertBotToken(context: Context): String =
        prefs(context).getString(KEY_ALERT_BOT_TOKEN, "").orEmpty().trim()
            .ifBlank { runCatching { BuildConfig.TELEGRAM_BOT_TOKEN }.getOrDefault("") }

    fun getLastAlertedFailedRunId(context: Context, owner: String, repo: String): Long {
        val key = "$KEY_LAST_FAILED_RUN_PREFIX${owner.trim()}_${repo.trim()}"
        return prefs(context).getLong(key, -1L)
    }

    fun setLastAlertedFailedRunId(context: Context, owner: String, repo: String, runId: Long) {
        val key = "$KEY_LAST_FAILED_RUN_PREFIX${owner.trim()}_${repo.trim()}"
        prefs(context).edit { putLong(key, runId) }
    }
}

class GitHubToolClient(
    private val context: Context? = null,
    private val explicitToken: String? = null
) {
    init {
        if (context != null && explicitToken == null) {
            GitHubTokenStore.load(context)
        }
    }

    private fun currentToken(): String {
        if (explicitToken != null) return explicitToken.trim()
        if (context != null) {
            val loaded = GitHubTokenStore.load(context)
            if (loaded.isNotEmpty()) return loaded
        }
        return GitHubTokenStore.resolveToken()
    }

    private fun openGitHubConnection(urlString: String, method: String = "GET"): HttpURLConnection {
        val token = currentToken()
        return (URL(urlString).openConnection() as HttpURLConnection).apply {
            requestMethod = method
            setRequestProperty("Accept", "application/vnd.github+json")
            setRequestProperty("X-GitHub-Api-Version", "2022-11-28")
            setRequestProperty("Content-Type", "application/json")
            if (token.isNotBlank()) {
                setRequestProperty("Authorization", "Bearer $token")
            }
            connectTimeout = 15_000
            readTimeout = 30_000
        }
    }

    private fun readResponseBody(conn: HttpURLConnection): String {
        val stream = if (conn.responseCode in 200..299) conn.inputStream else conn.errorStream
        return stream?.bufferedReader()?.use { it.readText() }.orEmpty()
    }

    suspend fun getOpenIssues(owner: String, repo: String, limit: Int = 10): String =
        withContext(Dispatchers.IO) {
            val cleanOwner = owner.trim()
            val cleanRepo = repo.trim()
            if (cleanOwner.isBlank() || cleanRepo.isBlank()) {
                return@withContext "Error: Repository must be in 'owner/repo' format."
            }

            val safeLimit = limit.coerceIn(1, 50)
            val url = "https://api.github.com/repos/$cleanOwner/$cleanRepo/issues?state=open&per_page=$safeLimit"
            val conn = openGitHubConnection(url, "GET")
            val code = conn.responseCode
            val body = readResponseBody(conn)
            conn.disconnect()

            if (code !in 200..299) {
                return@withContext "Error fetching open issues for $cleanOwner/$cleanRepo (HTTP $code): $body"
            }

            val issues = JSONArray(body)
            if (issues.length() == 0) {
                return@withContext "No open issues found in $cleanOwner/$cleanRepo."
            }

            buildString {
                append("Open issues in $cleanOwner/$cleanRepo:\n")
                for (i in 0 until issues.length()) {
                    val item = issues.getJSONObject(i)
                    if (item.has("pull_request")) continue
                    val number = item.optInt("number")
                    val title = item.optString("title", "(untitled)")
                    append("#$number: $title\n")
                }
            }.trim()
        }

    suspend fun getFileShaAndContent(
        owner: String,
        repo: String,
        path: String,
        branch: String = "main"
    ): Pair<String?, String?> = withContext(Dispatchers.IO) {
        val cleanOwner = owner.trim()
        val cleanRepo = repo.trim()
        val cleanPath = path.trim().trimStart('/')
        val cleanBranch = branch.trim().ifBlank { "main" }

        val url = "https://api.github.com/repos/$cleanOwner/$cleanRepo/contents/$cleanPath?ref=$cleanBranch"
        val conn = openGitHubConnection(url, "GET")
        val code = conn.responseCode
        val body = readResponseBody(conn)
        conn.disconnect()

        if (code !in 200..299) return@withContext null to null
        val json = JSONObject(body)
        val sha = json.optString("sha").takeIf { it.isNotBlank() }
        val encoded = json.optString("content").replace("\n", "")
        val decoded = if (encoded.isNotBlank()) {
            String(Base64.getDecoder().decode(encoded), Charsets.UTF_8)
        } else null
        sha to decoded
    }

    suspend fun upsertWorkflowFile(
        owner: String,
        repo: String,
        workflowPath: String,
        yamlContent: String,
        commitMessage: String = "Update GitHub Actions workflow via AI agent",
        branch: String = "main"
    ): String = withContext(Dispatchers.IO) {
        if (currentToken().isBlank()) {
            return@withContext "Error: GitHub token is not configured. Set it in the GitHub Token menu."
        }
        val cleanOwner = owner.trim()
        val cleanRepo = repo.trim()
        val cleanPath = workflowPath.trim().trimStart('/')
        val cleanBranch = branch.trim().ifBlank { "main" }

        if (cleanOwner.isBlank() || cleanRepo.isBlank()) {
            return@withContext "Error: Repository owner and name are required."
        }
        if (!cleanPath.startsWith(".github/workflows/")) {
            return@withContext "Error: Workflow path must start with '.github/workflows/' (got '$cleanPath')."
        }

        val (existingSha, _) = getFileShaAndContent(cleanOwner, cleanRepo, cleanPath, cleanBranch)
        val encodedContent = Base64.getEncoder().encodeToString(yamlContent.toByteArray(Charsets.UTF_8))

        val payload = JSONObject().apply {
            put("message", commitMessage)
            put("content", encodedContent)
            put("branch", cleanBranch)
            if (existingSha != null) {
                put("sha", existingSha)
            }
        }

        val url = "https://api.github.com/repos/$cleanOwner/$cleanRepo/contents/$cleanPath"
        val conn = openGitHubConnection(url, "PUT").apply {
            doOutput = true
        }
        conn.outputStream.use { it.write(payload.toString().toByteArray(Charsets.UTF_8)) }

        val code = conn.responseCode
        val body = readResponseBody(conn)
        conn.disconnect()

        if (code in 200..299) {
            val commitSha = runCatching {
                JSONObject(body).optJSONObject("commit")?.optString("sha")?.take(7)
            }.getOrNull().orEmpty()
            "Successfully updated `$cleanPath` on `$cleanOwner/$cleanRepo` ($cleanBranch) [commit $commitSha]."
        } else {
            "Error updating workflow (HTTP $code): $body"
        }
    }

    suspend fun getFailedWorkflowRuns(
        owner: String,
        repo: String,
        limit: Int = 5
    ): String = withContext(Dispatchers.IO) {
        if (currentToken().isBlank()) {
            return@withContext "Error: GitHub token is not configured. Set it in the GitHub Token menu."
        }
        val cleanOwner = owner.trim()
        val cleanRepo = repo.trim()
        val safeLimit = limit.coerceIn(1, 25)

        val url = "https://api.github.com/repos/$cleanOwner/$cleanRepo/actions/runs?status=failure&per_page=$safeLimit"
        val conn = openGitHubConnection(url, "GET")
        val code = conn.responseCode
        val body = readResponseBody(conn)
        conn.disconnect()

        if (code !in 200..299) {
            return@withContext "Error fetching workflow runs (HTTP $code): $body"
        }

        val runs = JSONObject(body).optJSONArray("workflow_runs") ?: return@withContext "No failed runs found."
        if (runs.length() == 0) return@withContext "No failed workflow runs on $cleanOwner/$cleanRepo."

        buildString {
            for (i in 0 until runs.length()) {
                val r = runs.getJSONObject(i)
                val id = r.optLong("id")
                val name = r.optString("name", "workflow")
                val branch = r.optString("head_branch", "unknown")
                val sha = r.optString("head_sha").take(7)
                val htmlUrl = r.optString("html_url")
                val jobsSummary = getFailedJobsForRun(cleanOwner, cleanRepo, id)
                append("Run #$id | $name ($branch @ $sha)\nURL: $htmlUrl\nFailed jobs: $jobsSummary\n\n")
            }
        }.trim()
    }

    suspend fun getLatestNewFailedRun(
        owner: String,
        repo: String
    ): String? = withContext(Dispatchers.IO) {
        if (currentToken().isBlank()) return@withContext null
        val appCtx = context?.applicationContext ?: return@withContext null

        val cleanOwner = owner.trim()
        val cleanRepo = repo.trim()
        if (cleanOwner.isBlank() || cleanRepo.isBlank()) return@withContext null

        val lastAlertedId = GitHubTokenStore.getLastAlertedFailedRunId(appCtx, cleanOwner, cleanRepo)
        val url = "https://api.github.com/repos/$cleanOwner/$cleanRepo/actions/runs?status=failure&per_page=1"
        val conn = openGitHubConnection(url, "GET")
        val code = conn.responseCode
        val body = readResponseBody(conn)
        conn.disconnect()

        if (code !in 200..299) return@withContext null

        val runs = JSONObject(body).optJSONArray("workflow_runs") ?: return@withContext null
        if (runs.length() == 0) return@withContext null

        val latest = runs.getJSONObject(0)
        val runId = latest.optLong("id", -1L)
        if (runId <= 0L || runId == lastAlertedId) return@withContext null

        GitHubTokenStore.setLastAlertedFailedRunId(appCtx, cleanOwner, cleanRepo, runId)

        val name = latest.optString("name", "workflow")
        val branch = latest.optString("head_branch", "unknown")
        val sha = latest.optString("head_sha").take(7)
        val htmlUrl = latest.optString("html_url")
        val jobsSummary = getFailedJobsForRun(cleanOwner, cleanRepo, runId)

        "⚠️ *GitHub Actions Build Failed*\n" +
            "Repo: `$cleanOwner/$cleanRepo`\n" +
            "Run `#$runId` — *$name* (`$branch` @ `$sha`)\n" +
            "Failed jobs: $jobsSummary\n" +
            "$htmlUrl"
    }

    private fun getFailedJobsForRun(owner: String, repo: String, runId: Long): String {
        return runCatching {
            val conn = openGitHubConnection(
                "https://api.github.com/repos/$owner/$repo/actions/runs/$runId/jobs?filter=latest",
                "GET"
            )
            val code = conn.responseCode
            val body = readResponseBody(conn)
            conn.disconnect()
            if (code !in 200..299) return "unable to read jobs (HTTP $code)"

            val jobs = JSONObject(body).optJSONArray("jobs") ?: return "none"
            val failed = mutableListOf<String>()
            for (i in 0 until jobs.length()) {
                val j = jobs.getJSONObject(i)
                if (j.optString("conclusion") == "failure") {
                    val jobName = j.optString("name")
                    val steps = j.optJSONArray("steps")
                    val failedSteps = mutableListOf<String>()
                    if (steps != null) {
                        for (s in 0 until steps.length()) {
                            val st = steps.getJSONObject(s)
                            if (st.optString("conclusion") == "failure") {
                                failedSteps.add(st.optString("name"))
                            }
                        }
                    }
                    val stepSuffix = if (failedSteps.isNotEmpty()) " [steps: ${failedSteps.joinToString(", ")}]" else ""
                    failed.add("$jobName$stepSuffix")
                }
            }
            if (failed.isEmpty()) "none" else failed.joinToString("; ")
        }.getOrElse { "error reading jobs" }
    }

    suspend fun rerunFailedJobs(
        owner: String,
        repo: String,
        runId: Long
    ): String = withContext(Dispatchers.IO) {
        if (currentToken().isBlank()) {
            return@withContext "Error: GitHub token is not configured. Set it in the GitHub Token menu."
        }
        val cleanOwner = owner.trim()
        val cleanRepo = repo.trim()
        if (cleanOwner.isBlank() || cleanRepo.isBlank() || runId <= 0L) {
            return@withContext "Error: Missing valid owner, repo, or run_id."
        }

        val url = "https://api.github.com/repos/$cleanOwner/$cleanRepo/actions/runs/$runId/rerun-failed-jobs"
        val conn = openGitHubConnection(url, "POST").apply {
            doOutput = true
        }
        conn.outputStream.use { it.write("{}".toByteArray(Charsets.UTF_8)) }
        val code = conn.responseCode
        val body = readResponseBody(conn)
        conn.disconnect()

        if (code in 200..299) {
            "Triggered re-run of failed jobs for run #$runId on $cleanOwner/$cleanRepo."
        } else {
            "Error re-running failed jobs for run #$runId (HTTP $code): $body"
        }
    }
}
