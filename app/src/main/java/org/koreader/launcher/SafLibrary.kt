package org.koreader.launcher

import android.annotation.TargetApi
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import android.util.Log
import java.util.concurrent.ConcurrentHashMap

/**
 * Scoped storage "library folders": persisted ACTION_OPEN_DOCUMENT_TREE grants exposed to native
 * code as a virtual tree under /saf/<FolderName>/... (see koreader-base safshim.c).
 *
 * Called from the native thread via JNI (safStat/safList/safOpen in MainActivity).
 */
@TargetApi(21)
class SafLibrary(private val context: Context) {
    private data class Entry(val tree: Uri, val docId: String, val isDir: Boolean,
                             val size: Long, val mtime: Long)

    private val tag = "SafLibrary"
    private val cache = ConcurrentHashMap<String, Entry>()
    @Volatile private var roots: Map<String, Uri>? = null

    @Volatile var changed = false

    private fun isTree(uri: Uri) = uri.pathSegments.firstOrNull() == "tree"

    /** Folder display name -> tree URI, for every persisted tree grant. */
    fun roots(): Map<String, Uri> {
        roots?.let { return it }
        val res = LinkedHashMap<String, Uri>()
        for (perm in context.contentResolver.persistedUriPermissions) {
            val uri = perm.uri
            if (!perm.isReadPermission || !isTree(uri)) continue
            var name = try {
                val doc = DocumentsContract.buildDocumentUriUsingTree(uri,
                    DocumentsContract.getTreeDocumentId(uri))
                context.contentResolver.query(doc,
                    arrayOf(DocumentsContract.Document.COLUMN_DISPLAY_NAME), null, null, null)?.use {
                    if (it.moveToFirst()) it.getString(0) else null
                }
            } catch (e: Exception) {
                Log.w(tag, "cannot query root $uri: $e")
                null
            } ?: (uri.lastPathSegment ?: "folder").substringAfterLast(':').substringAfterLast('/')
            name = name.replace('/', '_').replace('\n', ' ').replace('\t', ' ')
            if (name.isEmpty() || name.startsWith(".")) name = "folder$name"
            var unique = name
            var n = 2
            while (res.containsKey(unique)) unique = "$name ($n)".also { n++ }
            res[unique] = uri
        }
        roots = res
        return res
    }

    private fun invalidate() {
        roots = null
        cache.clear()
        changed = true
    }

    fun onTreePicked(uri: Uri) {
        try {
            context.contentResolver.takePersistableUriPermission(uri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION)
            Log.i(tag, "library folder added: $uri")
        } catch (e: SecurityException) {
            Log.e(tag, "cannot persist grant for $uri: $e")
        }
        invalidate()
    }

    fun remove(name: String): Boolean {
        val uri = roots()[name] ?: return false
        try {
            context.contentResolver.releasePersistableUriPermission(uri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION)
        } catch (e: SecurityException) {
            Log.w(tag, "release $uri: $e")
        }
        Log.i(tag, "library folder removed: $name ($uri)")
        invalidate()
        return true
    }

    private fun normalize(path: String): String {
        var p = path
        while (p.length > 1 && p.endsWith("/")) p = p.dropLast(1)
        return p
    }

    /** Resolve a virtual path to an entry; null for "/saf" itself or unknown paths. */
    private fun resolve(path: String): Entry? {
        cache[path]?.let { return it }
        if (!path.startsWith("/saf/")) return null
        val parts = path.removePrefix("/saf/").split('/')
        val tree = roots()[parts[0]] ?: return null
        var cur = "/saf/" + parts[0]
        var entry = cache[cur] ?: Entry(tree, DocumentsContract.getTreeDocumentId(tree), true, 0, 0)
            .also { cache[cur] = it }
        for (i in 1 until parts.size) {
            if (parts[i].isEmpty()) continue
            val next = "$cur/${parts[i]}"
            if (cache[next] == null) {
                if (!entry.isDir) return null
                listChildren(cur, entry)
            }
            entry = cache[next] ?: return null
            cur = next
        }
        return entry
    }

    private fun listChildren(path: String, dir: Entry): List<Pair<String, Boolean>> {
        val out = ArrayList<Pair<String, Boolean>>()
        val uri = DocumentsContract.buildChildDocumentsUriUsingTree(dir.tree, dir.docId)
        val cols = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE,
            DocumentsContract.Document.COLUMN_SIZE,
            DocumentsContract.Document.COLUMN_LAST_MODIFIED)
        try {
            context.contentResolver.query(uri, cols, null, null, null)?.use { c ->
                while (c.moveToNext()) {
                    val name = c.getString(1) ?: continue
                    if (name.isEmpty() || name.contains('/') || name.contains('\n') || name.contains('\t'))
                        continue
                    val isDir = c.getString(2) == DocumentsContract.Document.MIME_TYPE_DIR
                    val size = if (c.isNull(3)) 0L else c.getLong(3)
                    val mtime = if (c.isNull(4)) 0L else c.getLong(4)
                    cache["$path/$name"] = Entry(dir.tree, c.getString(0), isDir, size, mtime)
                    out.add(Pair(name, isDir))
                }
            }
        } catch (e: Exception) {
            Log.e(tag, "list $path: $e")
        }
        return out
    }

    /** "d|size|mtime" / "f|size|mtime" (mtime in seconds), or null if missing. */
    fun stat(rawPath: String): String? {
        val path = normalize(rawPath)
        if (path == "/saf") return "d|0|0"
        val e = resolve(path) ?: return null
        return "${if (e.isDir) 'd' else 'f'}|${e.size}|${e.mtime / 1000}"
    }

    /** One "d\tname" / "f\tname" line per child, or null if not a directory. */
    fun list(rawPath: String): String? {
        val path = normalize(rawPath)
        if (path == "/saf") return roots().keys.joinToString("") { "d\t$it\n" }
        val e = resolve(path) ?: return null
        if (!e.isDir) return null
        return listChildren(path, e).joinToString("") { "${if (it.second) 'd' else 'f'}\t${it.first}\n" }
    }

    /** A new read-only fd (owned by the caller), or -1. */
    fun open(rawPath: String): Int {
        val e = resolve(normalize(rawPath)) ?: return -1
        if (e.isDir) return -1
        return try {
            val uri = DocumentsContract.buildDocumentUriUsingTree(e.tree, e.docId)
            context.contentResolver.openFileDescriptor(uri, "r")?.detachFd() ?: -1
        } catch (ex: Exception) {
            Log.e(tag, "open $rawPath: $ex")
            -1
        }
    }
}
