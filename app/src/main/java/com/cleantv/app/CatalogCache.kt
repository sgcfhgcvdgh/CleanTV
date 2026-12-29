package com.cleantv.app

import android.content.Context
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.InputStream
import java.io.OutputStream

/** Films or TV shows once they're ready to show: duplicates merged, names cleaned up. */
class CatalogPart(
    /** The merged list, in the same order as [titles]. */
    val lib: ShowLibrary,
    val titles: List<Title>,
    /** File type of each film, by stream id, where it isn't mp4. */
    val ext: Map<Int, String>,
) {
    fun sameAs(o: CatalogPart) = titles == o.titles && lib == o.lib && ext == o.ext
}

/**
 * The finished film and show lists, saved on the TV so Home opens straight from them. Without
 * this every launch read the provider's whole list and merged tens of thousands of names again.
 */
object CatalogCache {
    private const val VERSION = 1
    private var dir: File? = null

    fun init(context: Context) {
        if (dir == null) dir = context.filesDir
    }

    private fun file(kind: Kind): File? = dir?.let { File(it, if (kind == Kind.MOVIE) "films.bin" else "shows.bin") }

    /** When the saved list was made (0 if there is none). */
    fun savedAt(kind: Kind): Long = file(kind)?.takeIf { it.exists() }?.lastModified() ?: 0L

    fun clear() {
        Kind.values().forEach { file(it)?.delete() }
    }

    /** [account] marks whose list it is, so another login never opens it. */
    fun write(kind: Kind, account: Int, part: CatalogPart) {
        val f = file(kind) ?: return
        val tmp = File(f.parentFile, f.name + ".tmp")
        runCatching {
            tmp.outputStream().use { encode(it, kind, account, part) }
            if (!tmp.renameTo(f)) {
                f.delete(); tmp.renameTo(f)
            }
        }.onFailure { tmp.delete() }
    }

    fun read(kind: Kind, account: Int): CatalogPart? {
        val f = file(kind)?.takeIf { it.exists() } ?: return null
        return runCatching { f.inputStream().use { decode(it, kind, account) } }.getOrNull()
    }

    fun encode(to: OutputStream, kind: Kind, account: Int, part: CatalogPart) {
        val out = DataOutputStream(to.buffered(64 * 1024))
        // writeUTF holds at most 65,535 bytes; nothing real comes close.
        fun text(s: String?) = out.writeUTF(s.orEmpty().take(20_000))
        out.writeInt(VERSION); out.writeInt(kind.ordinal); out.writeInt(account)
        out.writeInt(part.lib.categories.size)
        for (c in part.lib.categories) {
            text(c.key); text(c.name); out.writeInt(c.order)
        }
        out.writeInt(part.titles.size)
        part.titles.forEachIndexed { i, t ->
            text(t.ref); text(part.lib.shows[i].name); text(t.name); text(t.year); text(t.poster); text(t.backdrop)
            out.writeDouble(t.rating ?: Double.NaN)
            out.writeInt(t.genres.size); t.genres.forEach { text(it) }
            text(t.plot); text(t.tmdb)
            out.writeInt(t.categoryKeys.size); t.categoryKeys.forEach { text(it) }
            out.writeLong(t.added)
            out.writeInt(t.ids.size); t.ids.forEach { out.writeInt(it) }
            out.writeInt(t.order)
        }
        out.writeInt(part.ext.size)
        for ((id, e) in part.ext) {
            out.writeInt(id); text(e)
        }
        out.flush()
    }

    fun decode(from: InputStream, kind: Kind, account: Int): CatalogPart? {
        val inp = DataInputStream(from.buffered(64 * 1024))
        if (inp.readInt() != VERSION || inp.readInt() != kind.ordinal || inp.readInt() != account) return null
        // Genres and categories repeat on thousands of titles: keep one copy of each.
        val pool = HashMap<String, String>()
        fun shared(): String = inp.readUTF().let { s -> pool.getOrPut(s) { s } }
        fun orNull(): String? = inp.readUTF().ifEmpty { null }
        val cats = List(inp.readInt()) { MergedCategory(shared(), inp.readUTF(), inp.readInt()) }
        val n = inp.readInt()
        val shows = ArrayList<Show>(n)
        val titles = ArrayList<Title>(n)
        val prefix = if (kind == Kind.MOVIE) "m:" else "s:"
        repeat(n) {
            val ref = inp.readUTF()
            val full = inp.readUTF()
            val name = inp.readUTF().let { if (it == full) full else it }
            val year = shared().ifEmpty { null }
            val poster = orNull()
            val backdrop = orNull()
            val rating = inp.readDouble().takeIf { !it.isNaN() }
            val genres = List(inp.readInt()) { shared() }
            val plot = orNull()
            val tmdb = orNull()
            val catKeys = LinkedHashSet<String>()
            repeat(inp.readInt()) { catKeys += shared() }
            val added = inp.readLong()
            val ids = List(inp.readInt()) { inp.readInt() }
            val order = inp.readInt()
            shows += Show(ref, full, ids, catKeys, poster, order)
            titles += Title(kind, prefix + ref, ref, name, year, poster, backdrop, rating, genres, plot, tmdb, catKeys, added, ids, order)
        }
        val ext = HashMap<Int, String>()
        repeat(inp.readInt()) { ext[inp.readInt()] = shared() }
        return CatalogPart(ShowLibrary(cats, shows), titles, ext)
    }
}
