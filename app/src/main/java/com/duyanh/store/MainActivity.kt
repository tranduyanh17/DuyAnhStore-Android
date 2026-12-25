package com.duyanh.store

import android.content.Intent
import android.database.sqlite.SQLiteDatabase
import android.net.Uri
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import android.widget.ToggleButton
import androidx.appcompat.app.AppCompatActivity
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.net.URL
import java.security.MessageDigest
import java.util.zip.GZIPInputStream
import kotlin.concurrent.thread

data class ChannelInfo(
    val version: String,
    val source: String,
    val apkUrl: String,
    val fallbackUrl: String
)

data class StoreApp(
    val id: String,
    val name: String,
    val packageName: String,
    val category: String,
    val stable: ChannelInfo,
    val beta: ChannelInfo
)

class MainActivity : AppCompatActivity() {

    private val releaseManifestUrl =
        "https://github.com/tranduyanh17/duyanhstore-catalog/releases/download/catalog-latest/manifest.json"
    private val releaseDbGzUrl =
        "https://github.com/tranduyanh17/duyanhstore-catalog/releases/download/catalog-latest/catalog.db.gz"

    private var catalogDb: SQLiteDatabase? = null
    private var useBeta = false
    private lateinit var adapter: AppAdapter
    private lateinit var tvStatus: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        val etSearch = findViewById<EditText>(R.id.etSearch)
        val btnSync = findViewById<Button>(R.id.btnSync)
        val tbChannel = findViewById<ToggleButton>(R.id.tbChannel)
        val rvApps = findViewById<RecyclerView>(R.id.rvApps)
        tvStatus = findViewById(R.id.tvStatus)

        adapter = AppAdapter { app ->
            val ch = if (useBeta) app.beta else app.stable
            val target = ch.apkUrl.ifBlank { ch.fallbackUrl }
            if (target.isNotBlank()) {
                startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(target)))
            }
        }
        rvApps.layoutManager = LinearLayoutManager(this)
        rvApps.adapter = adapter

        tbChannel.setOnCheckedChangeListener { _, isChecked ->
            useBeta = isChecked
            refreshList(etSearch.text?.toString().orEmpty())
        }

        etSearch.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                refreshList(s?.toString().orEmpty())
            }
        })

        btnSync.setOnClickListener {
            ensureCatalogDbReady(forceDownload = true)
        }

        ensureCatalogDbReady(forceDownload = false)
    }

    override fun onDestroy() {
        catalogDb?.close()
        catalogDb = null
        super.onDestroy()
    }

    private fun refreshList(query: String) {
        thread {
            val items = queryAppsFts(query, limit = 100, offset = 0)
            runOnUiThread { adapter.submit(items, useBeta) }
        }
    }

    private fun ensureCatalogDbReady(forceDownload: Boolean) {
        tvStatus.text = "Đang kiểm tra catalog..."
        thread {
            try {
                val dbFile = File(filesDir, "catalog.db")
                val gzFile = File(cacheDir, "catalog.db.gz")
                val shaFile = File(filesDir, "catalog.sha256")

                var expectedSha = ""
                try {
                    val manifest = JSONObject(URL(releaseManifestUrl).readText())
                    expectedSha = manifest.optString("sha256", "").trim()
                } catch (_: Exception) {
                }

                val localSha = if (shaFile.exists()) shaFile.readText().trim() else ""
                val needDownload = forceDownload ||
                    !dbFile.exists() ||
                    dbFile.length() == 0L ||
                    (expectedSha.isNotBlank() && expectedSha != localSha)

                if (needDownload) {
                    URL(releaseDbGzUrl).openStream().use { input ->
                        FileOutputStream(gzFile).use { out -> input.copyTo(out) }
                    }
                    val actualSha = sha256File(gzFile)
                    if (expectedSha.isNotBlank() && actualSha != expectedSha) {
                        throw Exception("Sai SHA-256: $actualSha")
                    }

                    val tmpDb = File(filesDir, "catalog.db.tmp")
                    GZIPInputStream(FileInputStream(gzFile).buffered()).use { gzin ->
                        FileOutputStream(tmpDb).use { out -> gzin.copyTo(out) }
                    }
                    if (dbFile.exists()) dbFile.delete()
                    tmpDb.renameTo(dbFile)
                    shaFile.writeText(actualSha)
                }

                catalogDb?.close()
                val db = SQLiteDatabase.openDatabase(
                    dbFile.absolutePath,
                    null,
                    SQLiteDatabase.OPEN_READONLY
                )
                catalogDb = db

                val count = db.rawQuery("SELECT COUNT(*) FROM apps", null).use { c ->
                    if (c.moveToFirst()) c.getInt(0) else 0
                }
                val items = queryAppsFts("", limit = 100, offset = 0)
                runOnUiThread {
                    tvStatus.text = "Catalog: $count apps"
                    adapter.submit(items, useBeta)
                }
            } catch (e: Exception) {
                runOnUiThread {
                    tvStatus.text = "Lỗi: ${e.message ?: "catalog"}"
                }
            }
        }
    }

    private fun queryAppsFts(query: String, limit: Int, offset: Int): List<StoreApp> {
        val db = catalogDb ?: return emptyList()
        val clean = query.trim().replace("'", " ")
        val results = ArrayList<StoreApp>(limit)

        val cursor = if (clean.isEmpty()) {
            db.rawQuery(
                """
                SELECT pkg, name, cat,
                       stable_ver, stable_src, stable_apk, stable_url,
                       beta_ver, beta_src, beta_apk, beta_url
                FROM apps
                ORDER BY name ASC
                LIMIT ? OFFSET ?
                """.trimIndent(),
                arrayOf(limit.toString(), offset.toString())
            )
        } else {
            val ftsQuery = clean.split(Regex("\\s+"))
                .filter { it.isNotBlank() }
                .joinToString(" AND ") { "\"$it\"*" }

            db.rawQuery(
                """
                SELECT a.pkg, a.name, a.cat,
                       a.stable_ver, a.stable_src, a.stable_apk, a.stable_url,
                       a.beta_ver, a.beta_src, a.beta_apk, a.beta_url
                FROM apps_fts f
                JOIN apps a ON a.rowid = f.rowid
                WHERE apps_fts MATCH ?
                ORDER BY name ASC
                LIMIT ? OFFSET ?
                """.trimIndent(),
                arrayOf(ftsQuery, limit.toString(), offset.toString())
            )
        }

        cursor.use { c ->
            while (c.moveToNext()) {
                val pkg = c.getString(0)
                results.add(
                    StoreApp(
                        id = pkg.replace('.', '_'),
                        name = c.getString(1),
                        packageName = pkg,
                        category = c.getString(2),
                        stable = ChannelInfo(
                            version = c.getString(3) ?: "Stable",
                            source = c.getString(4) ?: "fdroid",
                            apkUrl = c.getString(5) ?: "",
                            fallbackUrl = c.getString(6) ?: ""
                        ),
                        beta = ChannelInfo(
                            version = c.getString(7) ?: "Beta",
                            source = c.getString(8) ?: "aurora",
                            apkUrl = c.getString(9) ?: "",
                            fallbackUrl = c.getString(10) ?: ""
                        )
                    )
                )
            }
        }
        return results
    }

    private fun sha256File(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        FileInputStream(file).use { fis ->
            val buf = ByteArray(8192)
            var read = fis.read(buf)
            while (read > 0) {
                digest.update(buf, 0, read)
                read = fis.read(buf)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }
}

private class AppAdapter(
    private val onClick: (StoreApp) -> Unit
) : RecyclerView.Adapter<AppAdapter.VH>() {

    private var items: List<StoreApp> = emptyList()
    private var beta = false

    fun submit(newItems: List<StoreApp>, isBeta: Boolean) {
        items = newItems
        beta = isBeta
        notifyDataSetChanged()
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val v = LayoutInflater.from(parent.context).inflate(R.layout.item_app, parent, false)
        return VH(v)
    }

    override fun onBindViewHolder(holder: VH, position: Int) {
        val item = items[position]
        val ch = if (beta) item.beta else item.stable
        holder.tvName.text = item.name
        holder.tvPkg.text = item.packageName
        holder.tvMeta.text = "${item.category} • ${if (beta) "Beta" else "Stable"} ${ch.version} (${ch.source})"
        holder.itemView.setOnClickListener { onClick(item) }
    }

    override fun getItemCount(): Int = items.size

    class VH(view: View) : RecyclerView.ViewHolder(view) {
        val tvName: TextView = view.findViewById(R.id.tvName)
        val tvPkg: TextView = view.findViewById(R.id.tvPkg)
        val tvMeta: TextView = view.findViewById(R.id.tvMeta)
    }
}
