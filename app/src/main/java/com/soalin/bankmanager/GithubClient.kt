package com.soalin.bankmanager

import android.util.Base64
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import org.json.JSONArray
import org.json.JSONObject

const val REPO_OWNER = "dotleav"
const val REPO_NAME = "Soalin-Bank"
const val REPO_BRANCH = "main"

/** Branch berubah sejak dibaca: ref ditolak karena bukan fast-forward. */
class ConflictException(msg: String) : IOException(msg)

data class RepoConfig(val token: String) {
    val isComplete get() = token.isNotBlank()
}

/** Perubahan satu file. Isi text lewat content, file biner lewat blobSha, keduanya null berarti dihapus. */
data class Change(val path: String, val content: String? = null, val blobSha: String? = null)

class GithubClient(private val cfg: RepoConfig) {
    private val api = "https://api.github.com/repos/$REPO_OWNER/$REPO_NAME"

    private fun request(method: String, path: String, body: JSONObject? = null): Pair<Int, String> {
        val c = URL("$api/$path").openConnection() as HttpURLConnection
        try {
            c.requestMethod = method
            c.setRequestProperty("Authorization", "Bearer ${cfg.token}")
            c.setRequestProperty("Accept", "application/vnd.github+json")
            c.setRequestProperty("X-GitHub-Api-Version", "2022-11-28")
            if (body != null) {
                c.doOutput = true
                c.setRequestProperty("Content-Type", "application/json")
                c.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
            }
            val code = c.responseCode
            val stream = if (code in 200..299) c.inputStream else c.errorStream
            return code to stream?.bufferedReader()?.use { it.readText() }.orEmpty()
        } finally {
            c.disconnect()
        }
    }

    private fun ok(code: Int, text: String, what: String): String {
        if (code !in 200..299) throw IOException("$what gagal (HTTP $code): ${text.take(200)}")
        return text
    }

    private fun decode(b64: String): String =
        String(Base64.decode(b64.replace("\n", ""), Base64.DEFAULT), Charsets.UTF_8)

    /** Baca isi file di branch. Null bila file tidak ada. */
    fun readText(path: String): String? {
        val (code, text) = request("GET", "contents/$path?ref=$REPO_BRANCH")
        if (code == 404) return null
        val j = JSONObject(ok(code, text, "Baca $path"))
        val raw = j.optString("content", "")
        if (raw.isNotEmpty()) return decode(raw)
        // File > 1 MB: Contents API tidak mengembalikan isi, ambil lewat blob.
        val (bc, bt) = request("GET", "git/blobs/${j.getString("sha")}")
        return decode(JSONObject(ok(bc, bt, "Baca blob $path")).getString("content"))
    }

    /** Daftar path file (bukan folder) di branch yang diawali prefix. */
    fun listFiles(prefix: String): List<String> {
        val (code, text) = request("GET", "git/trees/$REPO_BRANCH?recursive=1")
        val arr = JSONObject(ok(code, text, "Baca tree")).getJSONArray("tree")
        return (0 until arr.length())
            .map { arr.getJSONObject(it) }
            .filter { it.getString("type") == "blob" && it.getString("path").startsWith(prefix) }
            .map { it.getString("path") }
    }

    /** Upload file biner sebagai blob, mengembalikan sha-nya untuk dipakai di commit. */
    fun createBlob(bytes: ByteArray): String {
        val body = JSONObject()
            .put("content", Base64.encodeToString(bytes, Base64.NO_WRAP))
            .put("encoding", "base64")
        val (code, text) = request("POST", "git/blobs", body)
        return JSONObject(ok(code, text, "Upload file")).getString("sha")
    }

    /** Semua perubahan jadi SATU commit di branch, tanpa PR. */
    fun commit(changes: List<Change>, message: String) {
        if (changes.isEmpty()) return
        val (rc, rt) = request("GET", "git/ref/heads/$REPO_BRANCH")
        val head = JSONObject(ok(rc, rt, "Baca branch")).getJSONObject("object").getString("sha")

        val (cc, ct) = request("GET", "git/commits/$head")
        val baseTree = JSONObject(ok(cc, ct, "Baca commit")).getJSONObject("tree").getString("sha")

        val tree = JSONArray()
        for (ch in changes) {
            val e = JSONObject().put("path", ch.path).put("mode", "100644").put("type", "blob")
            when {
                ch.blobSha != null -> e.put("sha", ch.blobSha)
                ch.content == null -> e.put("sha", JSONObject.NULL)
                else -> e.put("content", ch.content)
            }
            tree.put(e)
        }
        val (tc, tt) = request("POST", "git/trees", JSONObject().put("base_tree", baseTree).put("tree", tree))
        val newTree = JSONObject(ok(tc, tt, "Buat tree")).getString("sha")

        val (mc, mt) = request(
            "POST", "git/commits",
            JSONObject().put("message", message).put("tree", newTree).put("parents", JSONArray().put(head))
        )
        val newCommit = JSONObject(ok(mc, mt, "Buat commit")).getString("sha")

        val (uc, ut) = request("PATCH", "git/refs/heads/$REPO_BRANCH", JSONObject().put("sha", newCommit).put("force", false))
        if (uc == 422) throw ConflictException("Branch $REPO_BRANCH berubah saat menyimpan. Coba lagi.")
        ok(uc, ut, "Push ke $REPO_BRANCH")
    }
}
