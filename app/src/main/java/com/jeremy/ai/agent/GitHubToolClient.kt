package com.jeremy.ai.agent

import android.content.Context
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

    @Volatile
    private var cachedToken: String? = null

    fun load(context: Context): String {
        val saved = context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_TOKEN, "")
            .orEmpty()
            .trim()
        cachedToken = saved
        return saved
    }

    fun save(context: Context, token: String): String {
        val cleaned = token.trim()
        context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit { putString(KEY_TOKEN, cleaned) }
        cachedToken = cleaned
        return cleaned
    }

    fun clear(context: Context) {
        context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit { remove(KEY_TOKEN) }
        cachedToken = ""
    }

    fun resolveToken(): String {
        val memoryToken = cachedToken.orEmpty().trim()
        if (memoryToken.isNotEmpty()) return memoryToken
        return runCatching { BuildConfig.GITHUB_TOKEN }.getOrDefault("").trim()
    }

    fun hasToken(): Boolean = resolveToken().isNotEmpty()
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

    suspend fun getOpenIssues(owner: String, repo: String, limit: Int = 10): String =
        withContext(Dispatchers.IO) {
            val cleanOwner = owner.trim()
            val cleanRepo = repo.trim()
            if (cleanOwner.isBlank() || cleanRepo.isBlank()) {
                return@withContext "Error: Repository must be in 'owner/repo' format."
            }

            val url = "https://api.github.com/repos/$cleanOwner/$cleanRepo/issues?state=open&per_page=$limit"
            val conn = openGitHubConnection(url, "GET")
            val code = conn.responseCode
            val body = (if (code in 200..299) conn.inputStream else conn.errorStream)
                ?.bufferedReader()?.use { it.readText() }.orEmpty()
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
        val cleanPath = path.trimStart('/')
        val url = "https://api.github.com/repos/$owner/$repo/contents/$cleanPath?ref=$branch"
        val conn = openGitHubConnection(url, "GET")
        val code = conn.responseCode
        val body = (if (code in 200..299) conn.inputStream else conn.errorStream)
            ?.bufferedReader()?.use { it.readText() }.orEmpty()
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
        val cleanPath = workflowPath.trimStart('/')
        if (!cleanPath.startsWith(".github/workflows/")) {
            return@withContext "Error: Workflow path must start with '.github/workflows/' (got '$cleanPath')."
        }

        val (existingSha, _) = getFileShaAndContent(owner, repo, cleanPath, branch)
        val encodedContent = Base64.getEncoder().encodeToString(yamlContent.toByteArray(Charsets.UTF_8))

        val payload = JSONObject().apply {
            put("message", commitMessage)
            put("content", encodedContent)
            put("branch", branch)
            if (existingSha != null) {
                put("sha", existingSha)
            }
        }

        val url = "https://api.github.com/repos/$owner/$repo/contents/$cleanPath"
        val conn = openGitHubConnection(url, "PUT").apply {
            doOutput = true
        }
        conn.outputStream.use { it.write(payload.toString().toByteArray(Charsets.UTF_8)) }

        val code = conn.responseCode
        val body = (if (code in 200..299) conn.inputStream else conn.errorStream)
            ?.bufferedReader()?.use { it.readText() }.orEmpty()
        conn.disconnect()

        if (code in 200..299) {
            val commitSha = runCatching {
                JSONObject(body).optJSONObject("commit")?.optString("sha")?.take(7)
            }.getOrNull().orEmpty()
            "Successfully updated `$cleanPath` on `$owner/$repo` ($branch) [commit $commitSha]."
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
        val url = "https://api.github.com/repos/$owner/$repo/actions/runs?status=failure&per_page=$limit"
        val conn = openGitHubConnection(url, "GET")
        val code = conn.responseCode
        val body = (if (code in 200..299) conn.inputStream else conn.errorStream)
            ?.bufferedReader()?.use { it.readText() }.orEmpty()
        conn.disconnect()

        if (code !in 200..299) {
            return@withContext "Error fetching workflow runs (HTTP $code): $body"
        }

        val runs = JSONObject(body).optJSONArray("workflow_runs") ?: return@withContext "No failed runs found."
        if (runs.length() == 0) return@withContext "No failed workflow runs on $owner/$repo."

        buildString {
            for (i in 0 until runs.length()) {
                val r = runs.getJSONObject(i)
                val id = r.optLong("id")
                val name = r.optString("name", "workflow")
                val branch = r.optString("head_branch", "unknown")
                val sha = r.optString("head_sha").take(7)
                val htmlUrl = r.optString("html_url")
                val jobsSummary = getFailedJobsForRun(owner, repo, id)
                append("Run #$id | $name ($branch @ $sha)\nURL: $htmlUrl\nFailed jobs: $jobsSummary\n\n")
            }
        }.trim()
    }

    private fun getFailedJobsForRun(owner: String, repo: String, runId: Long): String {
        return runCatching {
            val conn = openGitHubConnection(
                "https://api.github.com/repos/$owner/$repo/actions/runs/$runId/jobs?filter=latest",
                "GET"
            )
            val code = conn.responseCode
            val body = (if (code in 200..299) conn.inputStream else conn.errorStream)
                ?.bufferedReader()?.use { it.readText() }.orEmpty()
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
        val url = "https://api.github.com/repos/$owner/$repo/actions/runs/$runId/rerun-failed-jobs"
        val conn = openGitHubConnection(url, "POST").apply {
            doOutput = true
        }
        conn.outputStream.use { it.write("{}".toByteArray(Charsets.UTF_8)) }
        val code = conn.responseCode
        val body = (if (code in 200..299) conn.inputStream else conn.errorStream)
            ?.bufferedReader()?.use { it.readText() }.orEmpty()
        conn.disconnect()

        if (code in 200..299) {
            "Triggered re-run of failed jobs for run #$runId on $owner/$repo."
        } else {
            "Error re-running failed jobs for run #$runId (HTTP $code): $body"
        }
    }
}
