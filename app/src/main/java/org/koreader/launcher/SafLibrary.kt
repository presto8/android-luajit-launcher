package org.koreader.launcher

import android.annotation.TargetApi
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import android.system.OsConstants
import android.util.Log
import java.util.concurrent.ConcurrentHashMap

/**
 * Scoped storage "library folders": persisted ACTION_OPEN_DOCUMENT_TREE grants exposed to native
 * code as a virtual tree under /saf/<FolderName>/... (see koreader-base safshim.c).
 *
 * Called from the native thread via JNI (saf* methods in MainActivity). Mutating calls return
 * 0 / a new fd on success, or a negative errno.
 */
@TargetApi(21)
class SafLibrary(private val context: Context) {
    private data class Entry(val tree: Uri, val docId: String, val isDir: Boolean,
                             val size: Long, val mtime: Long)

    private val tag = "SafLibrary"
    private val cache = ConcurrentHashMap<String, Entry>()
    /** Files opened for writing: their size/mtime are re-queried on stat. */
    private val dirty = ConcurrentHashMap<String, Boolean>()
    @Volatile private var roots: Map<String, Uri>? = null
    @Volatile private var writable: Set<String> = emptySet()

    @Volatile var changed = false

    private val resolver get() = context.contentResolver

    private fun isTree(uri: Uri) = uri.pathSegments.firstOrNull() == "tree"

    /** Folder display name -> tree URI, for every persisted tree grant. */
    fun roots(): Map<String, Uri> {
        roots?.let { return it }
        val res = LinkedHashMap<String, Uri>()
        val rw = HashSet<String>()
        for (perm in resolver.persistedUriPermissions) {
            val uri = perm.uri
            if (!perm.isReadPermission || !isTree(uri)) continue
            var name = try {
                val doc = DocumentsContract.buildDocumentUriUsingTree(uri,
                    DocumentsContract.getTreeDocumentId(uri))
                resolver.query(doc,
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
            if (perm.isWritePermission) rw.add(unique)
        }
        writable = rw
        roots = res
        return res
    }

    private fun rootName(path: String) = path.removePrefix("/saf/").substringBefore('/')

    private fun isWritable(path: String): Boolean {
        roots()
        return path.startsWith("/saf/") && writable.contains(rootName(path))
    }

    private fun invalidate() {
        roots = null
        cache.clear()
        dirty.clear()
        changed = true
    }

    /** Forget cached entries for path and everything below it. */
    private fun forget(path: String) {
        cache.remove(path)
        dirty.remove(path)
        val prefix = "$path/"
        // (no removeIf: minSdk < 24)
        for (k in cache.keys.toList()) if (k.startsWith(prefix)) cache.remove(k)
        for (k in dirty.keys.toList()) if (k.startsWith(prefix)) dirty.remove(k)
    }

    fun onTreePicked(uri: Uri) {
        val rw = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        try {
            resolver.takePersistableUriPermission(uri, rw)
            Log.i(tag, "library folder added (read/write): $uri")
        } catch (e: SecurityException) {
            try {
                resolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                Log.i(tag, "library folder added (read-only): $uri")
            } catch (e2: SecurityException) {
                Log.e(tag, "cannot persist grant for $uri: $e2")
            }
        }
        invalidate()
    }

    fun remove(name: String): Boolean {
        val uri = roots()[name] ?: return false
        val flags = if (writable.contains(name))
            Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        else Intent.FLAG_GRANT_READ_URI_PERMISSION
        try {
            resolver.releasePersistableUriPermission(uri, flags)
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
        while (p.contains("//")) p = p.replace("//", "/")
        return p
    }

    private fun parentOf(path: String) = path.substringBeforeLast('/')
    private fun nameOf(path: String) = path.substringAfterLast('/')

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

    private val docCols = arrayOf(
        DocumentsContract.Document.COLUMN_DOCUMENT_ID,
        DocumentsContract.Document.COLUMN_DISPLAY_NAME,
        DocumentsContract.Document.COLUMN_MIME_TYPE,
        DocumentsContract.Document.COLUMN_SIZE,
        DocumentsContract.Document.COLUMN_LAST_MODIFIED)

    private fun listChildren(path: String, dir: Entry): List<Pair<String, Boolean>> {
        val out = ArrayList<Pair<String, Boolean>>()
        val uri = DocumentsContract.buildChildDocumentsUriUsingTree(dir.tree, dir.docId)
        try {
            resolver.query(uri, docCols, null, null, null)?.use { c ->
                while (c.moveToNext()) {
                    val name = c.getString(1) ?: continue
                    if (name.isEmpty() || name.contains('/') || name.contains('\n') || name.contains('\t'))
                        continue
                    val isDir = c.getString(2) == DocumentsContract.Document.MIME_TYPE_DIR
                    val size = if (c.isNull(3)) 0L else c.getLong(3)
                    val mtime = if (c.isNull(4)) 0L else c.getLong(4)
                    val child = "$path/$name"
                    if (!dirty.containsKey(child))
                        cache[child] = Entry(dir.tree, c.getString(0), isDir, size, mtime)
                    out.add(Pair(name, isDir))
                }
            }
        } catch (e: Exception) {
            Log.e(tag, "list $path: $e")
        }
        return out
    }

    /** Fresh size/mtime for one document (after it was written). */
    private fun refresh(path: String, e: Entry): Entry {
        return try {
            val uri = DocumentsContract.buildDocumentUriUsingTree(e.tree, e.docId)
            resolver.query(uri, docCols, null, null, null)?.use { c ->
                if (!c.moveToFirst()) return e
                val size = if (c.isNull(3)) 0L else c.getLong(3)
                val mtime = if (c.isNull(4)) 0L else c.getLong(4)
                e.copy(size = size, mtime = mtime).also { cache[path] = it }
            } ?: e
        } catch (ex: Exception) {
            Log.w(tag, "refresh $path: $ex")
            e
        }
    }

    /** "d|size|mtime|w" / "f|size|mtime|r" (mtime in seconds; w = writable), or null if missing. */
    fun stat(rawPath: String): String? {
        val path = normalize(rawPath)
        if (path == "/saf") return "d|0|0|r"
        var e = resolve(path) ?: return null
        if (dirty.containsKey(path)) e = refresh(path, e)
        val w = if (isWritable(path)) 'w' else 'r'
        return "${if (e.isDir) 'd' else 'f'}|${e.size}|${e.mtime / 1000}|$w"
    }

    /** One "d\tname" / "f\tname" line per child, or null if not a directory. */
    fun list(rawPath: String): String? {
        val path = normalize(rawPath)
        if (path == "/saf") return roots().keys.joinToString("") { "d\t$it\n" }
        val e = resolve(path) ?: return null
        if (!e.isDir) return null
        return listChildren(path, e).joinToString("") { "${if (it.second) 'd' else 'f'}\t${it.first}\n" }
    }

    private fun docUri(e: Entry) = DocumentsContract.buildDocumentUriUsingTree(e.tree, e.docId)

    /** Create a document named like the last path component; returns its entry or a negative errno. */
    private fun create(path: String, mime: String): Pair<Entry?, Int> {
        val parentPath = parentOf(path)
        val name = nameOf(path)
        if (name.isEmpty() || name == "." || name == "..") return Pair(null, -OsConstants.EINVAL)
        val parent = resolve(parentPath) ?: return Pair(null, -OsConstants.ENOENT)
        if (!parent.isDir) return Pair(null, -OsConstants.ENOTDIR)
        val uri = try {
            DocumentsContract.createDocument(resolver, docUri(parent), mime, name)
        } catch (ex: Exception) {
            Log.e(tag, "create $path: $ex")
            null
        } ?: return Pair(null, -OsConstants.EIO)
        val docId = DocumentsContract.getDocumentId(uri)
        // Providers may adjust the name (e.g. append " (1)"): re-list the parent to find out.
        forget(path)
        listChildren(parentPath, parent)
        val e = cache[path]
        if (e == null || e.docId != docId) {
            Log.w(tag, "create $path: provider chose another name ($docId)")
            try { DocumentsContract.deleteDocument(resolver, uri) } catch (_: Exception) {}
            forget(path)
            return Pair(null, -OsConstants.EIO)
        }
        return Pair(e, 0)
    }

    /**
     * Open with POSIX open(2) flags. Returns a new fd (owned by the caller) or a negative errno.
     * O_APPEND is applied by the caller (fcntl) since providers don't all support "wa".
     */
    fun open(rawPath: String, flags: Int): Int {
        val path = normalize(rawPath)
        val acc = flags and OsConstants.O_ACCMODE
        val wantWrite = acc != OsConstants.O_RDONLY || (flags and OsConstants.O_TRUNC) != 0
        val creat = (flags and OsConstants.O_CREAT) != 0
        val excl = (flags and OsConstants.O_EXCL) != 0
        if ((wantWrite || creat) && !isWritable(path)) return -OsConstants.EACCES

        var e = resolve(path)
        if (e != null && creat && excl) return -OsConstants.EEXIST
        if (e == null) {
            if (!creat) return -OsConstants.ENOENT
            val (ne, err) = create(path, "application/octet-stream")
            if (ne == null) return err
            e = ne
        }
        if (e.isDir) return -OsConstants.EISDIR
        val mode = when {
            !wantWrite -> "r"
            (flags and OsConstants.O_TRUNC) != 0 -> "rwt"
            else -> "rw"
        }
        return try {
            val fd = resolver.openFileDescriptor(docUri(e), mode)?.detachFd() ?: -1
            if (fd < 0) return -OsConstants.EIO
            if (wantWrite) dirty[path] = true
            fd
        } catch (ex: java.io.FileNotFoundException) {
            Log.e(tag, "open $rawPath ($mode): $ex")
            forget(path)
            -OsConstants.ENOENT
        } catch (ex: SecurityException) {
            Log.e(tag, "open $rawPath ($mode): $ex")
            -OsConstants.EACCES
        } catch (ex: Exception) {
            Log.e(tag, "open $rawPath ($mode): $ex")
            -OsConstants.EIO
        }
    }

    fun mkdir(rawPath: String): Int {
        val path = normalize(rawPath)
        if (!isWritable(path)) return -OsConstants.EACCES
        if (resolve(path) != null) return -OsConstants.EEXIST
        return create(path, DocumentsContract.Document.MIME_TYPE_DIR).second
    }

    /** dir = false: unlink(2) semantics; dir = true: rmdir(2) (only empty directories). */
    fun delete(rawPath: String, dir: Boolean): Int {
        val path = normalize(rawPath)
        if (!isWritable(path)) return -OsConstants.EACCES
        if (path.count { it == '/' } < 3) return -OsConstants.EBUSY  // never delete a root
        val e = resolve(path) ?: return -OsConstants.ENOENT
        if (dir && !e.isDir) return -OsConstants.ENOTDIR
        if (!dir && e.isDir) return -OsConstants.EISDIR
        if (dir && listChildren(path, e).isNotEmpty()) return -OsConstants.ENOTEMPTY
        return try {
            if (DocumentsContract.deleteDocument(resolver, docUri(e))) {
                forget(path)
                0
            } else -OsConstants.EIO
        } catch (ex: Exception) {
            Log.e(tag, "delete $path: $ex")
            forget(path)
            -OsConstants.EIO
        }
    }

    /** rename(2) within one directory (replacing an existing target file). */
    fun rename(rawFrom: String, rawTo: String): Int {
        val from = normalize(rawFrom)
        val to = normalize(rawTo)
        if (from == to) return 0
        if (!isWritable(from) || !isWritable(to)) return -OsConstants.EACCES
        if (parentOf(from) != parentOf(to)) return -OsConstants.EXDEV
        val e = resolve(from) ?: return -OsConstants.ENOENT
        resolve(to)?.let { t ->
            if (t.isDir != e.isDir) return if (t.isDir) -OsConstants.EISDIR else -OsConstants.ENOTDIR
            val err = delete(to, t.isDir)
            if (err != 0) return err
        }
        return try {
            val newUri = DocumentsContract.renameDocument(resolver, docUri(e), nameOf(to))
                ?: return -OsConstants.EIO
            forget(from)
            forget(to)
            val parentPath = parentOf(to)
            resolve(parentPath)?.let { listChildren(parentPath, it) }
            val ne = cache[to]
            if (ne == null || ne.docId != DocumentsContract.getDocumentId(newUri)) {
                Log.w(tag, "rename $from -> $to: provider chose another name")
                return -OsConstants.EIO
            }
            0
        } catch (ex: Exception) {
            Log.e(tag, "rename $from -> $to: $ex")
            forget(from)
            -OsConstants.EIO
        }
    }
}