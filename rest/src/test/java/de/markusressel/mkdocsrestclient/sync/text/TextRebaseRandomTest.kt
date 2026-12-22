package de.markusressel.mkdocsrestclient.sync.text

import java.time.Duration
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.junit.jupiter.api.Assertions.assertTimeoutPreemptively

/** The random tests of the web client (rebase.spec.ts), with the same seeds, and those of pages that went wrong on Android */
class TextRebaseRandomTest {

    private fun String.occurrences(part: String) = split(part).size - 1

    private fun String.shown() = replace("\n", "/")

    @Test
    fun `an edit the server has counts once in all short texts, wherever a diff places it`() {
        fun texts(length: Int): List<String> = if (length == 0) listOf("") else texts(length - 1).flatMap { listOf(it + "a", it + "\n") }
        val short = (0..3).flatMap(::texts)
        var count = 0
        for (base in short + texts(4) + texts(5)) {
            for (from in 0..base.length) {
                // only inserted, or only removed
                val changes = short.filter { it.isNotEmpty() }.map { TextSplice(from, 0, it) } + (1..base.length - from).map { TextSplice(from, it, "") }
                for (change in changes) {
                    val target = change.applyTo(base)
                    // a removed text with an equal line in it can be two changes for the diff
                    if (diffForMerge(base, target, Long.MAX_VALUE)!!.size != 1) continue
                    assertEquals(target, target.applySplices(rebaseSplices(base, target, target, serverDiff = listOf(change))!!), "$base, $target")
                    count++
                }
            }
        }
        assertTrue(count > 5000, "$count")
    }

    @Test
    fun `what both typed in the same place is there once, and nothing is lost`() {
        repeat(3_000) { seed ->
            val random = RandomNumbers(seed)
            val lines = List(2 + random(8)) { "Zeile $it mit Text $it." }
            val words = listOf("Ja.", "Nein.", "Ja. Ja.", "Oder?")
            // what someone typed after which line: nothing in most places
            fun typed() = lines.mapTo(ArrayList<String?>()) { if (random(3) == 0) random.of(words) else null }
            val anna = typed()
            val ben = typed()
            anna.toList().forEachIndexed { i, word ->
                // some of Anna's edits got to the server
                if (word != null && random(2) == 0) ben[i] = word
                // one is a part of the other one, so only the longer one stays
                if (word == "Ja. Ja." && ben[i] == "Ja.") ben[i] = null
                if (word == "Ja." && ben[i] == "Ja. Ja.") anna[i] = null
            }
            fun page(vararg by: List<String?>) =
                lines.flatMapIndexed { i, line -> listOf(line) + by.mapNotNull { it[i] }.distinct() }.toPage()
            // two different ones in the same place may come in any order
            fun sorted(text: String) = text.split("Zeile").map { part -> part.lines().let { listOf(it.first()) + it.drop(1).sorted() } }
            assertEquals(sorted(page(anna, ben)), sorted(rebase(page(), page(anna), page(ben))), "seed $seed")
        }
    }

    @Test
    fun `no insert is lost with several of each person, also next to halves of emojis`() {
        // some share their first half, some the second one
        val kept = listOf("a", "😀", "😁", "\n", "🐀", "🠀", "b")
        val typed = listOf("x", "y", "😂", "😃", "🐂", "🠂")
        repeat(20_000) { seed ->
            val random = RandomNumbers(seed)
            val from = random(4)
            val base = kept.subList(from, maxOf(from, 4 + random(4)))
            fun edit(): String {
                val parts = base.toMutableList()
                repeat(1 + random(3)) {
                    val text = List(1 + random(3)) { random.of(typed) }
                    parts.addAll(random(parts.size + 1), text)
                }
                return parts.joinToString("")
            }
            val local = edit()
            val server = edit()
            val result = rebase(base.joinToString(""), local, server)
            val seen = "seed $seed: ${listOf(base.joinToString(""), local, server, result)}"
            // a half of an emoji alone is not encoded as it is
            assertEquals(result, String(result.toByteArray()), seen)
            val lost = (kept + typed).filter { result.occurrences(it) < maxOf(local.occurrences(it), server.occurrences(it)) }
            assertEquals(emptyList(), lost, seen)
        }
    }

    @Test
    fun `no insert is lost in random texts of few letters`() {
        repeat(20_000) { seed ->
            val random = RandomNumbers(seed)
            fun text(length: Int) = String(CharArray(length) { "ab\n"[random(3)] })
            fun String.withInsert() = random(length + 1).let { at -> substring(0, at) + text(1 + random(4)) + substring(at) }
            val base = text(random(10))
            val local = base.withInsert()
            val server = base.withInsert()
            val result = rebase(base, local, server)
            assertTrue(result.hasInOrder(local) && result.hasInOrder(server), "seed $seed: ${listOf(base, local, server, result)}")
        }
    }

    /** A page of short lines, where [edits] replaces, by its number, a line by other lines */
    private fun page(count: Int, edits: Map<Int, List<String>>) = List(count) { edits[it] ?: listOf("Zeile $it mit Text $it.") }.flatten().toPage()

    @Test
    fun `an edit goes to its line when others changed all around it`() {
        val others = listOf(
            mapOf(2 to listOf("Alles neu davor."), 4 to listOf("Alles neu danach.")),
            mapOf(2 to listOf(), 4 to listOf()),
            mapOf(0 to listOf(), 1 to listOf(), 2 to listOf(), 4 to listOf("Ganz anders."), 5 to listOf()),
            mapOf(2 to listOf("Davor.", "Zeile 2 mit Text 2.", "Danach."), 4 to listOf("Davor.", "Zeile 4 mit Text 4.")),
        )
        val lines = listOf(
            listOf("Zeile 3 mit viel Text 3."), listOf("Zeile 3 mit Text 3.", "Eine neue Zeile."), listOf("Zeile 3."), listOf(),
            listOf("Zeile 3 ohne Text 3."), listOf("Etwas anderes."),
        )
        for (other in others) for (line in lines) {
            assertEquals(page(7, other + (3 to line)), rebase(page(7, mapOf()), page(7, mapOf(3 to line)), page(7, other)))
        }
    }

    @Test
    fun `random pages where each line is of one person merge exactly`() {
        repeat(5_000) { seed ->
            val random = RandomNumbers(seed)
            val count = 3 + random(8)
            val mine = HashMap<Int, List<String>>()
            val theirs = HashMap<Int, List<String>>()
            repeat(count) { i ->
                val line = "Zeile $i mit Text $i."
                val edits = listOf(
                    listOf(line, "Neu ${random(100)}."), listOf(line.replace("mit", "ohne")), listOf(line.replace(" mit", "")),
                    listOf("$line Mehr ${random(100)}."),
                )
                // never next to each other: such edits are one for a diff
                if (random(4) > 0) (if (i % 2 == 0) mine else theirs)[i] = random.of(edits)
            }
            assertEquals(page(count, mine + theirs), rebase(page(count, mapOf()), page(count, mine), page(count, theirs)), "seed $seed")
        }
    }

    @Test
    fun `text of which the server has a part is there once`() {
        repeat(5_000) { seed ->
            val random = RandomNumbers(seed)
            val lines = List(3 + random(6)) { "Zeile $it mit Text $it." }
            val typed = List(lines.size) { if (random(2) > 0) "Neu $it von Anna, ${random(100)}" else "" }
            // the server has the first characters of each, and Ben changed other lines
            val sent = typed.map { it.substring(0, random(it.length + 1)).trimEnd() }
            fun page(texts: List<String>, word: String) = lines.flatMapIndexed { i, line ->
                val isNext = typed[i].isNotEmpty() || typed.getOrNull(i + 1).orEmpty().isNotEmpty()
                listOfNotNull(if (isNext) line else line.replace("Text", word), texts[i].ifEmpty { null })
            }.toPage()
            val none = lines.map { "" }
            assertEquals(page(typed, "Bild"), rebase(page(none, "Text"), page(typed, "Text"), page(sent, "Bild")), "seed $seed")
        }
    }

    @Test
    fun `text after a deleted paragraph stays as it is when the server got only the deletion`() {
        val sentences = listOf(
            "Wir fahren im Sommer an die See.", "Das Haus liegt direkt am Strand.", "Der Hund kommt mit.", "Anna bucht das Haus.",
            "Wir brauchen Sonnencreme!", "Haben wir genug Handtücher?", "Am Freitag gibt es Fisch.", "Oma kommt am Sonntag.",
        )
        repeat(10_000) { seed ->
            val random = RandomNumbers(seed)
            val pool = sentences.toMutableList()
            val paragraphs = List(3 + random(2)) { List(1 + random(2)) { pool.removeAt(random(pool.size)) }.joinToString(" ") }
            val rest = paragraphs.put(random(paragraphs.size), 1)
            val at = random(rest.size)
            val line = rest[at]
            val words = line.split(" ")
            val mine = listOf(
                rest.put(at, 1, "\n$line"),
                rest.put(at, 0, "Bitte noch Brot kaufen."),
                rest.put(at, 1, words.put(random(words.size + 1), 0, "noch").joinToString(" ")),
                rest.put(at, 1, "$line Bitte noch Brot kaufen."),
            )[random(4)]
            fun List<String>.text() = joinToString("\n\n") + "\n"
            assertEquals(mine.text(), rebase(paragraphs.text(), mine.text(), rest.text()), "seed $seed: ${paragraphs.text()}")
        }
    }

    @Test
    fun `a replaced word stays as it is when the server got only the paragraph deleted before`() {
        val sentences = listOf(
            "Wir fahren im Sommer an die See.", "Das Haus liegt direkt am Strand.", "Der Hund kommt mit.", "Anna bucht das Haus.",
            "Wir brauchen Sonnencreme!", "Haben wir genug Handtücher?", "Am Freitag gibt es Fisch.", "Oma kommt am Sonntag.",
        )
        val typed = listOf("Morgen", "Brot", "vielleicht", "Winter", "Kaffee", "Opa", "noch", "Berge", "kaufen", "unser")
        for (gap in listOf("\n", "\n\n")) repeat(10_000) { seed ->
            val random = RandomNumbers(seed)
            val pool = sentences.toMutableList()
            val paragraphs = List(3 + random(2)) { List(1 + random(2)) { pool.removeAt(random(pool.size)) }.joinToString(" ") }
            val rest = paragraphs.put(random(paragraphs.size), 1)
            val at = random(rest.size)
            val words = rest[at].split(" ")
            val mine = rest.put(at, 1, words.put(random(words.size), 1, random.of(typed)).joinToString(" "))
            fun List<String>.text() = joinToString(gap) + "\n"
            assertEquals(mine.text(), rebase(paragraphs.text(), mine.text(), rest.text()), "seed $seed: ${paragraphs.text()}")
        }
    }

    @Test
    fun `text that I only added takes nothing of others with it`() {
        val items = listOf("Milch", "Brot kaufen", "Haus streichen", "Regen")
        for (fill in listOf(listOf(""), listOf("x", "---", ""))) {
            val words = listOf("bald", "morgen", "zusammen") + fill
            repeat(10_000) { seed ->
                val random = RandomNumbers(seed)
                val page = List(2 + random(5)) { i ->
                    listOfNotNull(if (random(2) > 0) random.of(fill) else null, "${random.of(items)} ${10 + i}")
                }.flatten() + fill.drop(random(fill.size + 1))
                val mine = page.toMutableList()
                repeat(1 + random(4)) {
                    val word = random.of(words)
                    val at = random(mine.size)
                    if (random(2) > 0) mine.add(at, word)
                    else mine[at] = mine[at].split(" ").let { line -> line.put(random(line.size + 1), 0, word) }.joinToString(" ").trim()
                }
                // the other one changes one number
                val at = random.of(page.indices.filter { Regex(" 1\\d$").containsMatchIn(page[it]) })
                val before = page[at].substringAfterLast(' ')
                val after = if (random(2) > 0) "${before}77" else "77"
                val theirs = page.put(at, 1, page[at].substringBeforeLast(' ') + " " + after)
                // in one piece, in its line, and all else as I typed it
                val wanted = mine.toPage().replaceFirst(Regex(" $before\\b"), " $after")
                assertEquals(wanted, rebase(page.toPage(), mine.toPage(), theirs.toPage()), "seed $seed: $page")
            }
        }
    }

    @Test
    fun `lines that nobody touched stay as they are next to deleted, replaced and moved ones`() {
        repeat(20_000) { seed ->
            val random = RandomNumbers(seed)
            val names = listOf("Milch", "Brot", "Eier", "Tee", "Kaffee", "Butter", "Mehl", "Salz")
            val list = names.take(4 + random(5)).map { it + listOf("", " 10", " holen")[random(3)] }
            val from = random(list.size)
            val count = 1 + random(2)
            val touched = list.drop(from).take(count)
            val rest = list.put(from, count)
            val edit = random(4)
            val mine = listOf(
                rest, rest.put(from, 0, "Saft"), rest.put(from, 0, "alles erledigt"),
                rest.put(random(rest.size + 1), 0, *touched.toTypedArray()),
            )[edit]
            val at = from + random(touched.size)
            val line = list[at]
            val kind = random(11)
            val theirs = listOf(
                list.put(at, 1, "${line}77"), list.put(at, 1, "$line 3 Liter"), list.put(at, 1, "Obst"), list.put(at, 1, "Obst und Nudeln"),
                list.put(at + random(2), 0, "Obst"), list.put(at, 1, "$line 3 Liter", "Obst"), list.put(at, 1),
                list.put(from, count, "gestern Brot"), list.put(from, count, "Obst"), list.put(at, 1, "frische $line"),
                list.put(at, 1, "ganz viel $line", "Obst"),
            )[kind]
            val result = rebase(list.toPage(), mine.toPage(), theirs.toPage())
            val lines = result.lines()
            val typed = listOf(listOf(), listOf("Saft"), listOf("alles", "erledigt"), listOf())[edit]
            val missing = (rest + if (kind in setOf(4, 5, 10)) listOf("Obst") else listOf()).filter { it !in lines } +
                typed.filter { word -> result.split(Regex("\\s")).none { it.startsWith(word) } }
            assertEquals(emptyList(), missing, "seed $seed: ${listOf(list, mine, theirs, result)}")
        }
    }

    @Test
    fun `nothing that someone typed is lost in overlapping edits`() {
        repeat(3_000) { seed ->
            val random = RandomNumbers(seed)
            fun word() = String(CharArray(2 + random(5)) { "aeinrst"[random(7)] })
            val base = List(5 + random(40)) { word() + " .\n"[random(3)] }.joinToString("")
            fun edit(inserts: List<String>) = inserts.fold(base) { text, insert ->
                val from = random(text.length + 1)
                text.substring(0, from) + insert + text.drop(from + random(40))
            }
            val mine = listOf("<M1>", "<M2>", "<M3>")
            val theirs = listOf("[T1 T1]", "[T2 T2]", "[T3 T3]")
            val local = edit(mine)
            val server = edit(theirs)
            val result = rebase(base, local, server)
            // a later one may have gone over an earlier one of the same person
            val typed = mine.filter { it in local } + theirs.filter { it in server }
            assertEquals(emptyList(), typed.filter { it !in result }, "seed $seed")
        }
    }

    @Test
    fun `a number that someone changed stays whole and in its line`() {
        val names = listOf("Milch", "Brot", "Haus streichen", "Eier", "Samen", "Garten", "- Mehl", "- Salz")
        repeat(20_000) { seed ->
            val random = RandomNumbers(seed)
            val base = listOf("# Liste") + List(2 + random(7)) { if (random(5) < 2) "" else "${random.of(names)} ${1 + random(39)}" }
            val numbered = base.indices.filter { base[it].lastOrNull()?.isDigit() == true }.ifEmpty { return@repeat }
            val changed = random.of(numbered)
            val server = base.put(changed, 1, base[changed].substringBeforeLast(' ') + " " + (41 + random(58)))
            val local = base.toMutableList()
            val expected = server.toMutableList()
            fun both(edit: (MutableList<String>) -> Unit) = listOf(local, expected).forEach(edit)
            repeat(1 + random(3)) {
                val i = random(local.size)
                val word = random.of(listOf("bald", "Liter", "fuer Samstag"))
                when (random(3)) {
                    0 -> both { it.add(i + 1, "") }
                    1 -> both { it.add(i + 1, word) }
                    else -> both { it[i] = "${it[i]} $word".trim() }
                }
            }
            assertEquals(expected.toPage(), rebase(base.toPage(), local.toPage(), server.toPage()), "seed $seed: $base $local")
        }
    }

    /** Pages of short lines with typed words of random letters, some of which are also in the words of the page */
    private fun checkWords(remove: Boolean, move: Boolean) {
        repeat(20_000) { seed ->
            val random = RandomNumbers(seed)
            val base = listOf("start", "zwei", "drei")
            val typed = ArrayList<String>()
            fun MutableList<String>.type() = repeat(1 + random(3)) {
                val word = String(CharArray(8) { 'a' + random(26) })
                typed += word
                if (random(2) > 0) this[lastIndex] += " $word" else add(random(size + 1), word)
            }
            val local = base.toMutableList()
            if (remove || move) local.removeAt(random(3)).let { if (move) local.add(random(3), it) }
            local.type()
            val server = base.toMutableList().apply { type() }
            val result = rebase(base.toPage(), local.toPage(), server.toPage())
            val words = result.split(Regex("\\s"))
            assertEquals(emptyList(), typed.filter { it !in words }, "seed $seed: $local $server ${result.shown()}")
        }
    }

    @Test
    fun `typed words stay whole when both only add text`() = checkWords(remove = false, move = false)

    @Test
    fun `typed words stay whole when I removed a line`() = checkWords(remove = true, move = false)

    @Test
    fun `typed words stay whole when I moved a line`() = checkWords(remove = false, move = true)

    @Test
    fun `words stay whole and lines stay as they are when both add words anywhere`() {
        val names = listOf("Milch", "Brot", "Eier", "Tee", "Kaffee", "Haus streichen", "")
        for (isReplacing in listOf(false, true)) repeat(20_000) { seed ->
            val random = RandomNumbers(seed)
            var count = 0
            fun word() = String(CharArray(3 + random(5)) { 'a' + random(26) }) + count++
            // with blank lines, and lines that are there twice
            val base = List(3 + random(6)) { (random.of(names) + if (random(2) > 0) " ${10 + it}" else "").trim() }
            val typed = ArrayList<String>()
            fun MutableList<String>.type() = repeat(1 + random(3)) {
                val word = word().also { typed += it }
                val at = random(size)
                when (random(3)) {
                    0 -> add(at, word)
                    1 -> this[at] = "${this[at]} $word".trim()
                    else -> this[at] = "$word ${this[at]}".trim()
                }
            }
            val local = base.toMutableList()
            if (isReplacing) local[random(local.size)] = word().also { typed += it }
            local.type()
            val server = base.toMutableList().apply { type() }
            val result = rebase(base.toPage(), local.toPage(), server.toPage())
            val seen = "seed $seed: ${listOf(base.toPage(), local.toPage(), server.toPage(), result).map { it.shown() }}"
            val words = result.split(Regex("\\s")).toSet()
            assertEquals(emptyList(), typed.filter { it !in words }, seen)
            val lines = result.lines()
            fun List<String>.times(line: String) = count { it == line }
            val untouched = base.distinct().filter { it.isNotEmpty() && local.times(it) == base.times(it) && server.times(it) == base.times(it) }
            assertEquals(emptyList(), untouched.filter { lines.times(it) < base.times(it) }, seen)
        }
    }

    @Test
    fun `the text of one person stays as it is`() {
        val parts = listOf("Milch", "Brot", "10", " ", "\n", "-", "**fett**", "a.md", "ü")
        repeat(20_000) { seed ->
            val random = RandomNumbers(seed)
            fun text(length: Int) = List(length) { random.of(parts) }.joinToString("")
            fun String.edited(isOnlyAdded: Boolean): String {
                val at = random(length + 1)
                return substring(0, at) + text(random(4)) + drop(at + if (isOnlyAdded) 0 else random(9))
            }
            val base = text(random(12))
            val local = (0..random(4)).fold(base) { text, _ -> text.edited(isOnlyAdded = false) }
            // the server has nothing of it, or all
            assertEquals(local, rebase(base, local, base), "seed $seed: $base")
            assertEquals(local, rebase(base, local, local), "seed $seed: $base")
        }
    }

    @Test
    fun `huge pages are done in time`() {
        fun page(text: String) = (0 until 4000).joinToString("") { "$it$text\n" }
        fun other(word: String) = (0 until 4000).joinToString("") { "$it $word ${it * 7919 % 10007}\n" }
        val long = "aB3".repeat(100_000) + "-"
        assertTimeoutPreemptively(Duration.ofSeconds(20)) {
            assertEquals(page(" Hallo Welt"), rebase(page(""), page(" Hallo Welt"), page(" Hallo")))
            assertEquals("x ${long}Kirne y", rebase("x Birne y", "x ${long}Birne y", "x Kirne y"))
            val server = other("Zeile").replace("2000 Zeile", "2000 (von Ben) Zeile")
            assertEquals(other("Text").replace("2000 Text", "2000 (von Ben) Text"), rebase(other("Zeile"), other("Text"), server))
        }
    }
}
