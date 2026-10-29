package com.soalin.bankmanager

import java.text.Collator
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.Locale
import org.json.JSONObject

/** Tier yang dikenali app dan workflow. */
val TIERS = setOf("reguler", "premium")

/** Satu entri di index.json. */
data class Pkg(
    val id: String,
    val tier: String,
    val title: String,
    val category: String,
    val count: Int,
    val file: String
)

/** Data paket baru yang akan dikonversi GitHub Actions dari inbox/. */
data class ImportJob(val tier: String, val category: String, val name: String)

/** Operasi kelola, sama dengan scripts/manage.js. */
sealed class Op {
    data class Rename(val id: String, val title: String) : Op()
    data class Move(val id: String, val category: String) : Op()
    data class SetTier(val id: String, val tier: String) : Op()
    data class Delete(val id: String) : Op()
    data class RenameCategory(val from: String, val to: String, val tier: String?) : Op()
}

object BankIndex {
    private val collator = Collator.getInstance(Locale.forLanguageTag("id-ID"))
    private val order = Comparator<Pkg> { a, b ->
        collator.compare(a.category, b.category).takeIf { it != 0 } ?: collator.compare(a.title, b.title)
    }

    fun parse(text: String): List<Pkg> {
        val arr = JSONObject(text).getJSONArray("packages")
        return (0 until arr.length()).map { i ->
            val o = arr.getJSONObject(i)
            Pkg(
                id = o.getString("id"),
                tier = o.optString("tier", "reguler"),
                title = o.getString("title"),
                category = o.optString("category"),
                count = o.optInt("count"),
                file = o.optString("file")
            )
        }
    }

    /** Format sama dengan JSON.stringify(idx, null, 2) yang dipakai manage.js. */
    fun write(pkgs: List<Pkg>): String {
        val items = pkgs.sortedWith(order).joinToString(",\n") { p ->
            """    {
      "id": ${JSONObject.quote(p.id)},
      "tier": ${JSONObject.quote(p.tier)},
      "title": ${JSONObject.quote(p.title)},
      "category": ${JSONObject.quote(p.category)},
      "count": ${p.count},
      "file": ${JSONObject.quote(p.file)}
    }"""
        }
        val now = Instant.now().truncatedTo(ChronoUnit.MILLIS)
        return "{\n  \"version\": 1,\n  \"generatedAt\": \"$now\",\n  \"packages\": [\n$items\n  ]\n}\n"
    }
}

/**
 * Ubah satu field top-level di packages/<id>.json tanpa menulis ulang seluruh file.
 * Field title/category/tier ada sebelum "questions", jadi kemunculan pertama adalah top-level.
 */
object PackageJson {
    fun setField(text: String, key: String, value: String): String {
        val m = Regex("\"$key\": \"(?:[^\"\\\\]|\\\\.)*\"").find(text) ?: return text
        return text.substring(0, m.range.first) + "\"$key\": " + JSONObject.quote(value) +
            text.substring(m.range.last + 1)
    }
}

class BankRepo(private val gh: GithubClient) {

    fun load(): List<Pkg> =
        BankIndex.parse(gh.readText("index.json") ?: throw IllegalStateException("index.json tidak ada di branch"))

    /**
     * Antrikan paket baru: docx dan metadata JSON masuk ke inbox/ dalam satu commit.
     * Konversi dilakukan workflow di repo (.github/workflows/add-package.yml).
     */
    fun enqueue(job: ImportJob, docx: ByteArray): String {
        require(job.tier in TIERS) { "tier harus reguler atau premium" }
        val category = job.category.trim()
        val name = job.name.trim()
        require(category.isNotEmpty()) { "kategori belum diisi" }
        require(name.isNotEmpty()) { "nama paket belum diisi" }
        require(docx.isNotEmpty()) { "file docx kosong" }

        val stamp = System.currentTimeMillis().toString()
        val docxPath = "inbox/$stamp.docx"
        val jsonPath = "inbox/$stamp.json"
        val meta = JSONObject()
            .put("docx", docxPath)
            .put("tier", job.tier)
            .put("category", category)
            .put("name", name)
            .toString(2) + "\n"
        val message = "Antrikan paket: $name ($category, ${job.tier})"

        val blob = gh.createBlob(docx)
        retryOnConflict { gh.commit(listOf(Change(docxPath, blobSha = blob), Change(jsonPath, meta)), message) }
        return message
    }

    /** Jalankan satu operasi dan push sebagai satu commit. Mengembalikan pesan commit. */
    fun exec(op: Op): String = retryOnConflict { execOnce(op) }

    private fun execOnce(op: Op): String {
        val pkgs = load()
        val changes = mutableListOf<Change>()
        var next = pkgs
        var message = ""

        when (op) {
            is Op.Rename -> {
                val title = op.title.trim()
                require(title.isNotEmpty()) { "judul baru kosong" }
                val e = find(pkgs, op.id)
                next = replace(pkgs, e.copy(title = title))
                patch(e, mapOf("title" to title), changes)
                message = "Ganti nama: $title"
            }
            is Op.Move -> {
                val cat = op.category.trim()
                require(cat.isNotEmpty()) { "kategori tujuan kosong" }
                val e = find(pkgs, op.id)
                next = replace(pkgs, e.copy(category = cat))
                patch(e, mapOf("category" to cat), changes)
                message = "Pindah kategori: ${e.title} -> $cat"
            }
            is Op.SetTier -> {
                require(op.tier in TIERS) { "tier harus reguler atau premium" }
                val e = find(pkgs, op.id)
                require(e.tier != op.tier) { "paket sudah di tier ${op.tier}" }
                next = replace(pkgs, e.copy(tier = op.tier))
                patch(e, mapOf("tier" to op.tier), changes)
                message = "Tier ${op.tier}: ${e.title}"
            }
            is Op.Delete -> {
                val e = find(pkgs, op.id)
                next = pkgs.filter { it.id != e.id }
                if (e.file.startsWith("packages/")) changes += Change(e.file, null)
                gh.listFiles("images/packages/${e.id}/").forEach { changes += Change(it, null) }
                message = "Hapus paket: ${e.title}"
            }
            is Op.RenameCategory -> {
                val to = op.to.trim()
                require(to.isNotEmpty() && to != op.from) { "nama kategori baru tidak valid" }
                require(op.tier == null || op.tier in TIERS) { "tier tidak valid" }
                val hit = pkgs.filter { it.category == op.from && (op.tier == null || it.tier == op.tier) }
                require(hit.isNotEmpty()) { "kategori tidak ditemukan: ${op.from}" }
                val ids = hit.map { it.id }.toSet()
                next = pkgs.map { if (it.id in ids) it.copy(category = to) else it }
                hit.forEach { patch(it, mapOf("category" to to), changes) }
                message = "Kategori \"${op.from}\" -> \"$to\" (${hit.size} paket)"
            }
        }

        changes += Change("index.json", BankIndex.write(next))
        gh.commit(changes, message)
        return message
    }

    private fun find(pkgs: List<Pkg>, id: String): Pkg {
        require(id.isNotBlank()) { "id paket belum diisi" }
        require(!id.contains('/') && !id.contains('\\') && !id.contains("..")) { "id paket tidak valid: $id" }
        return pkgs.firstOrNull { it.id == id } ?: throw IllegalArgumentException("paket tidak ditemukan: $id")
    }

    private fun replace(pkgs: List<Pkg>, p: Pkg): List<Pkg> = pkgs.map { if (it.id == p.id) p else it }

    private fun patch(e: Pkg, fields: Map<String, String>, changes: MutableList<Change>) {
        if (!e.file.startsWith("packages/")) return
        val text = gh.readText(e.file) ?: return
        val updated = fields.entries.fold(text) { acc, (k, v) -> PackageJson.setField(acc, k, v) }
        changes += Change(e.file, updated)
    }
}

/**
 * Ulangi blok bila branch berubah saat menyimpan (ConflictException).
 * Blok harus membaca ulang state di dalamnya. Maksimal 3 percobaan.
 */
internal fun <T> retryOnConflict(block: () -> T): T {
    repeat(2) {
        try {
            return block()
        } catch (e: ConflictException) {
            // branch berubah di antara baca dan push: coba lagi dengan state baru
        }
    }
    return block()
}
