package dev.dheeraj.pocket.extras

import java.io.File
import java.io.OutputStream
import kotlin.math.max
import kotlin.math.min

/** Lets long work report how far it is and stop when asked. [step] throws to cancel. */
internal fun interface Steps {
    fun step(done: Int, total: Int)
}

/** A page to keep, with a quarter-turn change relative to how it looks now. */
internal data class PagePick(val index: Int, val turn: Int = 0)

/** A stream written in place of the source stream it came from. */
internal class Replacement(val dict: PdfDict, val bytes: ByteArray)

internal enum class PaperSize(val width: Double, val height: Double) {
    A4(595.28, 841.89), Letter(612.0, 792.0)
}

/** One photo for [PdfOps.fromPhotos]. JPEG data goes into the PDF as it is. */
internal class PhotoPage(
    val jpeg: File,
    val width: Int,
    val height: Int,
    val components: Int,
    /** Clockwise degrees needed to show the photo upright. */
    val rotation: Int,
)

internal object PdfOps {

    /** Joins whole documents in order and adds one bookmark per source file. */
    fun merge(sources: List<Pair<PdfFile, String>>, target: File, steps: Steps) {
        val total = sources.sumOf { it.first.pages.size }
        var done = 0
        PdfWriter(target).use { writer ->
            val book = BookBuilder(writer)
            val starts = ArrayList<Pair<String, PdfRef>>()
            for ((source, title) in sources) {
                val copier = Copier(source, writer, book.tree, source.pages.map { it.ref.number }, book.fieldNames)
                source.pages.forEachIndexed { index, page ->
                    val ref = copier.page(page, 0)
                    if (index == 0) starts += title to ref
                    book.pages += ref
                    copier.drain { _, _ -> steps.step(done, total) }
                    steps.step(++done, total)
                }
                book.absorb(source, copier)
                copier.drain { _, _ -> steps.step(done, total) }
            }
            book.bookmarks(starts)
            book.finish()
        }
    }

    /** Copies the chosen pages, in the given order, into [target]. */
    fun select(source: PdfFile, picks: List<PagePick>, target: File, keepOutline: Boolean, steps: Steps) {
        require(picks.isNotEmpty())
        PdfWriter(target).use { writer ->
            val book = BookBuilder(writer)
            val copier = Copier(source, writer, book.tree, picks.map { source.pages[it.index].ref.number }, book.fieldNames)
            picks.forEachIndexed { index, pick ->
                book.pages += copier.page(source.pages[pick.index], pick.turn)
                copier.drain { _, _ -> steps.step(index, picks.size) }
                steps.step(index + 1, picks.size)
            }
            book.absorb(source, copier)
            if (keepOutline) source.catalog["Outlines"]?.let { book.catalog["Outlines"] = copier.map(it) }
            copier.info()?.let { book.info = it }
            copier.drain { _, _ -> steps.step(picks.size, picks.size) }
            book.finish()
        }
    }

    /**
     * Copies everything reachable, unchanged except for streams [replace] returns something for.
     * With [encryptor] the copy is protected. Without one it is always readable, even if the source was not.
     */
    fun rewrite(
        source: PdfFile,
        target: File,
        encryptor: PdfEncryptor? = null,
        steps: Steps,
        replace: (PdfStream) -> Replacement? = { null },
    ) {
        PdfWriter(target, encryptor).use { writer ->
            val copier = Copier(source, writer, null, emptyList(), HashSet(), replace)
            val root = copier.map(source.trailer["Root"] ?: throw PdfDamagedException("no catalog")) as PdfRef
            val info = copier.info()
            copier.drain(steps)
            writer.finish(root, info)
        }
    }

    /** Draw a visible handwritten mark. The existing content, forms, links and other pages stay as PDF objects. */
    fun sign(source: PdfFile, index: Int, mark: InkMark, target: File, steps: Steps) {
        val page = source.pages.getOrNull(index) ?: throw ToolException("Choose a page first.")
        val space = PageSpace.of(source, page)
        val overlay = space.commands(mark)
        PdfWriter(target).use { writer ->
            val copier = Copier(source, writer, null, emptyList(), HashSet(),
                inkPage = page.ref.number, ink = overlay)
            val root = copier.map(source.trailer["Root"] ?: throw PdfDamagedException("no catalog")) as PdfRef
            val info = copier.info()
            copier.drain(steps)
            if (!copier.appliedInk) throw ToolException("Could not place this signature.")
            writer.finish(root, info)
        }
    }

    /** One photo per page. A null [paper] makes each page the shape of its photo. */
    fun fromPhotos(
        count: Int,
        target: File,
        paper: PaperSize?,
        margin: Double,
        steps: Steps,
        photo: (Int) -> PhotoPage,
    ) {
        PdfWriter(target).use { writer ->
            val book = BookBuilder(writer)
            for (index in 0 until count) {
                steps.step(index, count)
                book.pages += photoPage(writer, book.tree, photo(index), paper, margin)
            }
            steps.step(count, count)
            book.finish()
        }
    }

    private fun photoPage(writer: PdfWriter, tree: PdfRef, photo: PhotoPage, paper: PaperSize?, margin: Double): PdfRef {
        val image = writer.allocate()
        val space = if (photo.components == 1) "DeviceGray" else "DeviceRGB"
        writer.putStream(
            image,
            PdfDict(
                "Type" to PdfName("XObject"),
                "Subtype" to PdfName("Image"),
                "Width" to PdfNumber(photo.width),
                "Height" to PdfNumber(photo.height),
                "ColorSpace" to PdfName(space),
                "BitsPerComponent" to PdfNumber(8),
                "Filter" to PdfName("DCTDecode"),
            ),
            photo.jpeg.length(),
        ) { out -> photo.jpeg.inputStream().use { it.copyTo(out) } }

        val sideways = photo.rotation % 180 != 0
        val shownWidth = (if (sideways) photo.height else photo.width).toDouble()
        val shownHeight = (if (sideways) photo.width else photo.height).toDouble()
        val pageWidth: Double
        val pageHeight: Double
        if (paper == null) {
            // Long edge matches A4, which keeps every page a sensible size on screen and in print.
            val scale = PaperSize.A4.height / max(shownWidth, shownHeight)
            pageWidth = shownWidth * scale + margin * 2
            pageHeight = shownHeight * scale + margin * 2
        } else {
            val landscape = shownWidth > shownHeight
            pageWidth = if (landscape) paper.height else paper.width
            pageHeight = if (landscape) paper.width else paper.height
        }
        val fit = min((pageWidth - margin * 2) / shownWidth, (pageHeight - margin * 2) / shownHeight)
        val w = shownWidth * fit
        val h = shownHeight * fit
        val x = (pageWidth - w) / 2
        val y = (pageHeight - h) / 2
        val matrix = when (photo.rotation) {
            90 -> listOf(0.0, -h, w, 0.0, x, y + h)
            180 -> listOf(-w, 0.0, 0.0, -h, x + w, y + h)
            270 -> listOf(0.0, h, -w, 0.0, x + w, y)
            else -> listOf(w, 0.0, 0.0, h, x, y)
        }
        val content = "q ${matrix.joinToString(" ") { decimal(it) }} cm /Photo Do Q"
        val contents = writer.addStream(PdfDict(), content.toByteArray(Charsets.ISO_8859_1))
        return writer.add(
            PdfDict(
                "Type" to PdfName("Page"),
                "Parent" to tree,
                "MediaBox" to PdfArray(PdfNumber(0), PdfNumber(0), number(pageWidth), number(pageHeight)),
                "Resources" to PdfDict("XObject" to PdfDict("Photo" to image)),
                "Contents" to contents,
            ),
        )
    }

    private fun number(value: Double) = PdfNumber(decimal(value))
    private fun decimal(value: Double) = "%.3f".format(java.util.Locale.ROOT, value)
}

/** Collects pages and the document-level pieces that must survive a change of pages. */
private class BookBuilder(private val writer: PdfWriter) {
    val tree = writer.allocate()
    val pages = ArrayList<PdfRef>()
    val catalog = LinkedHashMap<String, PdfObject>()
    var info: PdfRef? = null

    private val fields = ArrayList<PdfObject>()
    private var form: PdfDict? = null
    private val fonts = LinkedHashMap<String, PdfObject>()
    val fieldNames = HashSet<String>()
    private val layers = ArrayList<PdfObject>()
    private val layerLists = LinkedHashMap<String, ArrayList<PdfObject>>()

    /** Carries over form fields, layers and language. Call after the pages of [source] were copied. */
    fun absorb(source: PdfFile, copier: Copier) {
        source.catalog["Lang"]?.let { catalog.getOrPut("Lang") { copier.map(it) } }

        val sourceForm = source.resolve(source.catalog["AcroForm"]) as? PdfDict
        if (sourceForm != null && copier.fieldRoots.isNotEmpty()) {
            for (root in copier.fieldRoots) fields += copier.map(root)
            val resources = source.resolve(sourceForm["DR"]) as? PdfDict
            (source.resolve(resources?.get("Font")) as? PdfDict)?.entries?.forEach { (name, font) ->
                fonts.getOrPut(name) { copier.map(font) }
            }
            if (form == null) form = PdfDict(
                sourceForm.entries.filterKeys { it == "DA" || it == "Q" }.mapValues { copier.map(it.value) },
            )
        }

        val sourceLayers = source.resolve(source.catalog["OCProperties"]) as? PdfDict ?: return
        (source.resolve(sourceLayers["OCGs"]) as? PdfArray)?.items?.forEach { layers += copier.map(it) }
        val defaults = source.resolve(sourceLayers["D"]) as? PdfDict ?: return
        for (key in listOf("ON", "OFF", "Order", "Locked", "RBGroups", "AS")) {
            val items = (source.resolve(defaults[key]) as? PdfArray)?.items ?: continue
            layerLists.getOrPut(key) { ArrayList() } += items.map(copier::map)
        }
    }

    fun bookmarks(starts: List<Pair<String, PdfRef>>) {
        if (starts.size < 2) return
        val root = writer.allocate()
        val refs = starts.map { writer.allocate() }
        starts.forEachIndexed { index, (title, page) ->
            val item = linkedMapOf(
                "Title" to PdfString(textBytes(title)),
                "Parent" to root,
                "Dest" to PdfArray(page, PdfName("Fit")),
            )
            refs.getOrNull(index - 1)?.let { item["Prev"] = it }
            refs.getOrNull(index + 1)?.let { item["Next"] = it }
            writer.put(refs[index], PdfDict(item))
        }
        writer.put(
            root,
            PdfDict(
                "Type" to PdfName("Outlines"),
                "First" to refs.first(),
                "Last" to refs.last(),
                "Count" to PdfNumber(refs.size),
            ),
        )
        catalog["Outlines"] = root
    }

    fun finish() {
        writer.put(
            tree,
            PdfDict("Type" to PdfName("Pages"), "Count" to PdfNumber(pages.size), "Kids" to PdfArray(pages)),
        )
        if (fields.isNotEmpty()) {
            catalog["AcroForm"] = (form ?: PdfDict()) + mapOf(
                "Fields" to PdfArray(fields),
                "DR" to PdfDict("Font" to PdfDict(fonts)),
            )
        }
        if (layers.isNotEmpty()) {
            catalog["OCProperties"] = PdfDict(
                "OCGs" to PdfArray(layers),
                "D" to PdfDict(layerLists.mapValues { PdfArray(it.value) }),
            )
        }
        val root = writer.add(PdfDict(linkedMapOf<String, PdfObject>("Type" to PdfName("Catalog"), "Pages" to tree) + catalog))
        writer.finish(root, info)
    }
}

/**
 * Copies objects from [source] into [writer], renumbering as it goes. Work is queued rather than recursive, so deep
 * object graphs cannot overflow the stack.
 *
 * With a [tree], only [kept] pages come along. Links to any other page become null.
 */
private class Copier(
    private val source: PdfFile,
    private val writer: PdfWriter,
    private val tree: PdfRef?,
    kept: List<Int>,
    private val takenNames: MutableSet<String>,
    private val replace: (PdfStream) -> Replacement? = { null },
    private val inkPage: Int? = null,
    private val ink: ByteArray? = null,
) {
    var appliedInk = false
        private set
    private val numbers = HashMap<Int, PdfRef>()
    private val queue = ArrayDeque<PdfRef>()
    private val allPages = if (tree == null) emptySet() else source.pages.mapTo(HashSet()) { it.ref.number }
    private var copied = 0

    /** Top-level form fields that have a widget on a copied page. */
    val fieldRoots = LinkedHashSet<PdfRef>()

    init {
        for (page in kept) numbers.getOrPut(page) { writer.allocate() }
    }

    fun map(value: PdfObject): PdfObject = when (value) {
        is PdfRef -> reference(value)
        is PdfArray -> PdfArray(value.items.map(::map))
        is PdfDict -> mapDict(value)
        is PdfStream -> PdfNull
        else -> value
    }

    private fun mapDict(value: PdfDict): PdfDict {
        val entries = LinkedHashMap<String, PdfObject>(value.entries.size)
        for ((key, item) in value.entries) {
            entries[key] = map(if (tree != null && isDestination(value, key)) explicitDestination(item) else item)
        }
        return PdfDict(entries)
    }

    private fun reference(ref: PdfRef): PdfObject {
        numbers[ref.number]?.let { return it }
        if (tree != null) {
            if (ref.number in allPages) return PdfNull
            if (ref.number in source.pageTreeNodes) return tree
        }
        return writer.allocate().also {
            numbers[ref.number] = it
            queue += ref
        }
    }

    fun page(page: PdfPage, turn: Int): PdfRef {
        val target = numbers.getValue(page.ref.number)
        collectFields(page)
        val entries = LinkedHashMap(mapDict(page.dict - DROPPED_FROM_PAGE).entries)
        entries["Type"] = PdfName("Page")
        entries["Parent"] = tree!!
        val rotation = (page.rotation + turn).mod(360)
        if (rotation == 0) entries.remove("Rotate") else entries["Rotate"] = PdfNumber(rotation)
        writer.put(target, PdfDict(entries))
        return target
    }

    fun info(): PdfRef? = (source.trailer["Info"] as? PdfRef)?.let(::reference) as? PdfRef

    /** Writes everything queued so far. */
    fun drain(steps: Steps) {
        while (true) {
            val ref = queue.removeFirstOrNull() ?: return
            val target = numbers.getValue(ref.number)
            val value = source.load(ref)
            if (inkPage == ref.number && ink != null && value is PdfDict) {
                val existing = value["Contents"]
                val streams = when (val resolved = source.resolve(existing)) {
                    PdfNull -> emptyList()
                    is PdfStream -> listOfNotNull(existing)
                    is PdfArray -> resolved.items
                    else -> throw ToolException("This page has unreadable contents.")
                }
                if (streams.any { it !is PdfRef }) throw ToolException("This page has unsupported drawing commands.")
                // Isolate any page-level transforms from the mark, even if the last stream changes the CTM.
                val prefix = writer.addStream(PdfDict(), "q\n".toByteArray())
                val suffix = writer.addStream(PdfDict(), "\nQ\n".toByteArray() + ink)
                val contents = PdfArray(listOf(prefix) + streams.map(::map) + suffix)
                writer.put(target, mapDict(value - setOf("Contents")) + mapOf("Contents" to contents))
                appliedInk = true
            } else write(target, value)
            copied++
            steps.step(copied, copied + queue.size)
        }
    }

    private fun write(target: PdfRef, value: PdfObject) {
        if (value !is PdfStream) {
            writer.put(target, map(value))
            return
        }
        val replacement = replace(value)
        if (replacement != null) {
            writer.putStream(target, mapDict(replacement.dict), replacement.bytes.size.toLong()) {
                it.write(replacement.bytes)
            }
            return
        }
        val dict = mapDict(withoutCrypt(value.dict) - setOf("Length"))
        writer.putStream(target, dict, source.openLength(value)) { out -> copy(value, out) }
    }

    private fun copy(stream: PdfStream, out: OutputStream) = source.open(stream).use { it.copyTo(out, 64 * 1024) }

    /** The Crypt filter only means something in the encrypted source. */
    private fun withoutCrypt(dict: PdfDict): PdfDict {
        val filters = source.filters(dict)
        if (filters.firstOrNull() != "Crypt") return dict
        val rest = dict - setOf("Filter", "DecodeParms")
        if (filters.size == 1) return rest
        return rest + mapOf(
            "Filter" to PdfArray(filters.drop(1).map(::PdfName)),
            "DecodeParms" to PdfArray(filters.indices.drop(1).map { source.decodeParams(dict, it) ?: PdfNull }),
        )
    }

    // Form fields

    private fun collectFields(page: PdfPage) {
        for (item in (source.resolve(page.dict["Annots"]) as? PdfArray)?.items.orEmpty()) {
            var ref = item as? PdfRef ?: continue
            var node = source.resolve(ref) as? PdfDict ?: continue
            if ((source.resolve(node["Subtype"]) as? PdfName)?.value != "Widget") continue
            var depth = 0
            while (depth++ < 32) {
                val parent = node["Parent"] as? PdfRef ?: break
                node = source.resolve(parent) as? PdfDict ?: break
                ref = parent
            }
            if (fieldRoots.add(ref)) keepNameUnique(ref, node)
        }
    }

    /** Two forms with the same field name would otherwise share one value once merged. */
    private fun keepNameUnique(root: PdfRef, field: PdfDict) {
        val name = (source.resolve(field["T"]) as? PdfString)?.bytes ?: return
        if (takenNames.add(String(name, Charsets.ISO_8859_1)) || root.number in numbers) return
        val wide = name.size >= 2 && name[0] == 0xFE.toByte() && name[1] == 0xFF.toByte()
        val renamed = generateSequence(2) { it + 1 }
            .map { name + " ($it)".toByteArray(if (wide) Charsets.UTF_16BE else Charsets.ISO_8859_1) }
            .first { takenNames.add(String(it, Charsets.ISO_8859_1)) }
        val target = writer.allocate()
        numbers[root.number] = target
        writer.put(target, mapDict(field + mapOf("T" to PdfString(renamed))))
    }

    // Links

    private fun isDestination(dict: PdfDict, key: String) =
        key == "Dest" || (key == "D" && (dict["S"] as? PdfName)?.value == "GoTo")

    private val destinations: Map<String, PdfObject> by lazy {
        val found = HashMap<String, PdfObject>()
        fun keep(name: String, value: PdfObject) {
            val target = source.resolve(value)
            found[name] = (if (target is PdfDict) source.resolve(target["D"]) else target)
        }
        (source.resolve(source.catalog["Dests"]) as? PdfDict)?.entries?.forEach { (name, value) -> keep(name, value) }
        val pending = ArrayDeque<PdfObject>()
        (source.resolve(source.catalog["Names"]) as? PdfDict)?.get("Dests")?.let(pending::add)
        var visited = 0
        while (pending.isNotEmpty() && visited++ < 100_000) {
            val node = source.resolve(pending.removeFirst()) as? PdfDict ?: continue
            (source.resolve(node["Kids"]) as? PdfArray)?.items?.let(pending::addAll)
            (source.resolve(node["Names"]) as? PdfArray)?.items?.chunked(2)?.forEach { pair ->
                val name = source.resolve(pair[0]) as? PdfString
                if (name != null && pair.size == 2) keep(String(name.bytes, Charsets.ISO_8859_1), pair[1])
            }
        }
        found
    }

    /** Named destinations live in the catalog, which is not copied, so links get the page they point to. */
    private fun explicitDestination(value: PdfObject): PdfObject = when (val target = source.resolve(value)) {
        is PdfName -> destinations[target.value] ?: PdfNull
        is PdfString -> destinations[String(target.bytes, Charsets.ISO_8859_1)] ?: PdfNull
        else -> value
    }

    private companion object {
        val DROPPED_FROM_PAGE = setOf("Parent", "Type", "Rotate", "B", "StructParents", "Tabs")
    }
}

/** PDF text strings are UTF-16 with a marker unless they are plain ASCII. */
internal fun textBytes(text: String): ByteArray =
    if (text.all { it.code in 32..126 }) text.toByteArray(Charsets.US_ASCII)
    else byteArrayOf(-2, -1) + text.toByteArray(Charsets.UTF_16BE)
