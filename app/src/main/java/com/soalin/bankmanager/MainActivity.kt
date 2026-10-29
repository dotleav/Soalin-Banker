package com.soalin.bankmanager

import android.content.Context
import android.content.SharedPreferences
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private const val DOCX_MIME = "application/vnd.openxmlformats-officedocument.wordprocessingml.document"

/**
 * Simpan token terenkripsi (Android Keystore). Token dari versi lama yang
 * masih ada di SharedPreferences biasa dipindah lalu dihapus dari sana.
 */
private fun securePrefs(ctx: Context): SharedPreferences {
    val key = MasterKey.Builder(ctx).setKeyScheme(MasterKey.KeyScheme.AES256_GCM).build()
    val secure = EncryptedSharedPreferences.create(
        ctx,
        "bank_secure",
        key,
        EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
        EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
    )
    val old = ctx.getSharedPreferences("bank", Context.MODE_PRIVATE)
    old.getString("token", null)?.let { token ->
        secure.edit().putString("token", token).apply()
        old.edit().remove("token").apply()
    }
    return secure
}

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent { MaterialTheme { BankApp() } }
    }
}

/** Dialog input satu field. */
private class Prompt(val label: String, val initial: String, val onOk: (String) -> Unit)

/** File .docx yang sudah dipilih, belum dikirim. */
private class PendingDocx(val name: String, val bytes: ByteArray)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun BankApp() {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val snack = remember { SnackbarHostState() }
    val prefs = remember { securePrefs(ctx) }

    var cfg by remember { mutableStateOf(RepoConfig(prefs.getString("token", "") ?: "")) }
    var pkgs by remember { mutableStateOf<List<Pkg>>(emptyList()) }
    var busy by remember { mutableStateOf(false) }
    var query by remember { mutableStateOf("") }
    var showSettings by remember { mutableStateOf(false) }
    var selected by remember { mutableStateOf<Pkg?>(null) }
    var prompt by remember { mutableStateOf<Prompt?>(null) }
    var confirmDelete by remember { mutableStateOf<Pkg?>(null) }
    var catAction by remember { mutableStateOf<String?>(null) }
    var pending by remember { mutableStateOf<PendingDocx?>(null) }

    fun notify(msg: String) {
        scope.launch { snack.showSnackbar(msg) }
    }

    /** Jalankan blok di IO, tampilkan busy, dan laporkan error ke snackbar. */
    fun <T> bg(block: () -> T, onOk: (T) -> Unit) {
        scope.launch {
            busy = true
            try {
                val r = withContext(Dispatchers.IO) { block() }
                onOk(r)
            } catch (e: Exception) {
                notify(e.message ?: "Terjadi error")
            } finally {
                busy = false
            }
        }
    }

    fun reload() = bg({ BankRepo(GithubClient(cfg)).load() }) { pkgs = it }

    fun exec(op: Op) = bg({ BankRepo(GithubClient(cfg)).exec(op) }) { msg ->
        notify("Berhasil: $msg")
        reload()
    }

    val picker = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri: Uri? ->
        if (uri == null) return@rememberLauncherForActivityResult
        bg({ readDocx(ctx, uri) }) { pending = it }
    }

    LaunchedEffect(Unit) {
        if (cfg.isComplete) reload() else showSettings = true
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Soalin Banker") },
                actions = {
                    TextButton(onClick = { picker.launch(DOCX_MIME) }, enabled = cfg.isComplete && !busy) { Text("Tambah") }
                    TextButton(onClick = { reload() }, enabled = cfg.isComplete && !busy) { Text("Muat ulang") }
                    TextButton(onClick = { showSettings = true }) { Text("Pengaturan") }
                }
            )
        },
        snackbarHost = { SnackbarHost(snack) }
    ) { pad ->
        val q = query.trim()
        val groups = pkgs
            .filter { q.isEmpty() || it.title.contains(q, true) || it.category.contains(q, true) }
            .groupBy { it.category }
            .toSortedMap()

        Column(Modifier.padding(pad).padding(12.dp).fillMaxSize()) {
            OutlinedTextField(
                value = query,
                onValueChange = { query = it },
                label = { Text("Cari paket / kategori") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )
            if (busy) LinearProgressIndicator(Modifier.fillMaxWidth().padding(top = 8.dp))
            Text(
                "${pkgs.size} paket · ${pkgs.sumOf { it.count }} soal",
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.padding(vertical = 6.dp)
            )
            LazyColumn(Modifier.weight(1f)) {
                for ((cat, list) in groups) {
                    item(key = "cat-$cat") {
                        CategoryHeader(cat, list.size, onRename = { catAction = cat })
                    }
                    for (p in list) {
                        item(key = p.id) { PackageRow(p, onClick = { selected = p }) }
                    }
                }
            }
            Text(
                "Tambah dari .docx: tekan Tambah. Konversi berjalan di GitHub dan butuh beberapa menit.",
                style = MaterialTheme.typography.bodySmall
            )
        }
    }

    // Detail paket dan aksinya
    selected?.let { p ->
        val other = if (p.tier == "reguler") "premium" else "reguler"
        AlertDialog(
            onDismissRequest = { selected = null },
            title = { Text(p.title) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text("Kategori: ${p.category}")
                    Text("Tier: ${p.tier} · ${p.count} soal")
                    Text("id: ${p.id}", style = MaterialTheme.typography.bodySmall)
                    TextButton(onClick = {
                        selected = null
                        prompt = Prompt("Judul baru", p.title) { exec(Op.Rename(p.id, it)) }
                    }) { Text("Ganti nama") }
                    TextButton(onClick = {
                        selected = null
                        prompt = Prompt("Kategori baru", p.category) { exec(Op.Move(p.id, it)) }
                    }) { Text("Pindah kategori") }
                    TextButton(onClick = {
                        selected = null
                        exec(Op.SetTier(p.id, other))
                    }) { Text("Pindah ke tier $other") }
                    TextButton(onClick = {
                        selected = null
                        confirmDelete = p
                    }) { Text("Hapus paket") }
                }
            },
            confirmButton = { TextButton(onClick = { selected = null }) { Text("Tutup") } }
        )
    }

    // Input satu field
    prompt?.let { p ->
        var value by remember(p) { mutableStateOf(p.initial) }
        AlertDialog(
            onDismissRequest = { prompt = null },
            title = { Text(p.label) },
            text = {
                OutlinedTextField(
                    value = value,
                    onValueChange = { value = it },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    val v = value.trim()
                    prompt = null
                    p.onOk(v)
                }) { Text("Simpan") }
            },
            dismissButton = { TextButton(onClick = { prompt = null }) { Text("Batal") } }
        )
    }

    // Isi paket baru dari docx yang dipilih
    pending?.let { doc ->
        var title by remember(doc) { mutableStateOf(doc.name) }
        var cat by remember(doc) { mutableStateOf("") }
        var tierSel by remember(doc) { mutableStateOf("reguler") }
        AlertDialog(
            onDismissRequest = { pending = null },
            title = { Text("Tambah paket") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = title, onValueChange = { title = it },
                        label = { Text("Nama paket") }, singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    OutlinedTextField(
                        value = cat, onValueChange = { cat = it },
                        label = { Text("Kategori") }, singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        FilterChip(selected = tierSel == "reguler", onClick = { tierSel = "reguler" }, label = { Text("reguler") })
                        FilterChip(selected = tierSel == "premium", onClick = { tierSel = "premium" }, label = { Text("premium") })
                    }
                }
            },
            confirmButton = {
                TextButton(
                    enabled = title.isNotBlank() && cat.isNotBlank(),
                    onClick = {
                        val job = ImportJob(tierSel, cat.trim(), title.trim())
                        pending = null
                        bg({ BankRepo(GithubClient(cfg)).enqueue(job, doc.bytes) }) { msg ->
                            notify("Dikirim. $msg. Muat ulang beberapa menit lagi.")
                        }
                    }
                ) { Text("Kirim") }
            },
            dismissButton = { TextButton(onClick = { pending = null }) { Text("Batal") } }
        )
    }

    // Konfirmasi hapus
    confirmDelete?.let { p ->
        AlertDialog(
            onDismissRequest = { confirmDelete = null },
            title = { Text("Hapus paket?") },
            text = { Text("\"${p.title}\" (${p.count} soal) dan gambarnya akan dihapus dari repo. Tidak bisa dibatalkan dari app.") },
            confirmButton = {
                TextButton(onClick = {
                    confirmDelete = null
                    exec(Op.Delete(p.id))
                }) { Text("Hapus") }
            },
            dismissButton = { TextButton(onClick = { confirmDelete = null }) { Text("Batal") } }
        )
    }

    // Ganti nama kategori (bisa dibatasi ke satu tier)
    catAction?.let { from ->
        var to by remember(from) { mutableStateOf(from) }
        var tierSel by remember(from) { mutableStateOf<String?>(null) }
        AlertDialog(
            onDismissRequest = { catAction = null },
            title = { Text("Ganti nama kategori") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = to,
                        onValueChange = { to = it },
                        label = { Text("Nama baru") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        FilterChip(selected = tierSel == null, onClick = { tierSel = null }, label = { Text("Semua") })
                        FilterChip(selected = tierSel == "reguler", onClick = { tierSel = "reguler" }, label = { Text("reguler") })
                        FilterChip(selected = tierSel == "premium", onClick = { tierSel = "premium" }, label = { Text("premium") })
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    val t = to.trim()
                    catAction = null
                    exec(Op.RenameCategory(from, t, tierSel))
                }) { Text("Simpan") }
            },
            dismissButton = { TextButton(onClick = { catAction = null }) { Text("Batal") } }
        )
    }

    if (showSettings) {
        var t by remember { mutableStateOf(cfg.token) }
        AlertDialog(
            onDismissRequest = { showSettings = false },
            title = { Text("Pengaturan GitHub") },
            text = {
                OutlinedTextField(
                    value = t, onValueChange = { t = it },
                    label = { Text("Token (Contents: read & write)") },
                    singleLine = true, visualTransformation = PasswordVisualTransformation()
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    cfg = RepoConfig(t.trim())
                    prefs.edit().putString("token", cfg.token).apply()
                    showSettings = false
                    reload()
                }) { Text("Simpan") }
            },
            dismissButton = { TextButton(onClick = { showSettings = false }) { Text("Batal") } }
        )
    }
}

/** Baca nama dan isi file docx yang dipilih. Dipanggil di IO. */
private fun readDocx(ctx: Context, uri: Uri): PendingDocx {
    val name = ctx.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
        ?.use { c -> if (c.moveToFirst()) c.getString(0) else null }
        ?: uri.lastPathSegment
        ?: "paket"
    val bytes = ctx.contentResolver.openInputStream(uri)?.use { it.readBytes() }
        ?: error("file tidak bisa dibuka")
    // .docx adalah zip, jadi harus diawali "PK".
    require(bytes.size > 4 && bytes[0] == 'P'.code.toByte() && bytes[1] == 'K'.code.toByte()) { "file bukan .docx" }
    return PendingDocx(name.removeSuffix(".docx"), bytes)
}

@Composable
private fun CategoryHeader(cat: String, n: Int, onRename: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().padding(top = 12.dp, bottom = 4.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text("$cat ($n)", style = MaterialTheme.typography.titleSmall, modifier = Modifier.weight(1f))
        TextButton(onClick = onRename) { Text("Ubah") }
    }
}

@Composable
private fun PackageRow(p: Pkg, onClick: () -> Unit) {
    Card(Modifier.fillMaxWidth().padding(vertical = 3.dp).clickable(onClick = onClick)) {
        Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(p.title, maxLines = 2, style = MaterialTheme.typography.bodyLarge)
                Text("${p.count} soal", style = MaterialTheme.typography.bodySmall)
            }
            AssistChip(onClick = onClick, label = { Text(p.tier) })
        }
    }
}
