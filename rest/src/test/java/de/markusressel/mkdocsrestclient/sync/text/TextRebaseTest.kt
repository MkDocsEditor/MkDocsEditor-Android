package de.markusressel.mkdocsrestclient.sync.text

import com.squareup.moshi.Moshi
import com.squareup.moshi.Types
import java.time.Duration
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.junit.jupiter.api.Assertions.assertTimeoutPreemptively

class TextRebaseTest {

    @Test
    fun `local and server edits in different places are both kept`() {
        assertEquals("ALPHA\nbeta\ngamma\n", rebase("alpha\nbeta\n", "alpha\nbeta\ngamma\n", "ALPHA\nbeta\n"))
    }

    @Test
    fun `no local edits leave the server text alone`() {
        assertEquals(emptyList(), rebaseSplices("same", "same", "other"))
    }

    @Test
    fun `local insert moves with server inserts before it`() {
        assertEquals("server: hello brave world", rebase("hello world", "hello brave world", "server: hello world"))
    }

    @Test
    fun `local delete of text the server changed does not delete the server text around it`() {
        assertEquals("a  c", rebase("a b c", "a  c", "a b c"))
        assertEquals("X c", rebase("a b c", "a c", "X b c"))
    }

    @Test
    fun `a local replace keeps what the server inserted inside the replaced text`() {
        assertEquals("a X Y c", rebase("a b c", "a X c", "a b Y c"))
    }

    @Test
    fun `a local replace does not delete twice what the server deleted too`() {
        // two versions of a word, both stay
        assertEquals("aX abf", rebase("abcdef", "aX", "abf"))
        assertEquals("a b X", rebase("a b c d e f", "a b X", "a b f"))
    }

    @Test
    fun `a concurrent server edit inside a large local rewrite survives`() {
        val base = (1..300).joinToString("") { "line $it of the page\n" }
        // far more than the edit distance diffed by character
        val local = base.replace("line", "LINE")
        val server = base.replace("line 150 of", "line 150 (by the server) of")

        assertEquals(local.replace("LINE 150 of", "LINE 150 (by the server) of"), rebase(base, local, server))
    }

    @Test
    fun `server edits survive even a local rewrite that is a single splice`() {
        val random = Random(7)
        val base = String(CharArray(3000) { 'a' + random.nextInt(26) })
        val local = String(CharArray(3000) { 'a' + random.nextInt(26) })
        val server = base.substring(0, 1500) + "SERVER TEXT" + base.substring(1500)
        assertEquals(1, TextDiff.diff(base, local).size)

        val result = rebase(base, local, server)
        assertTrue(local in result && "SERVER TEXT" in result)
    }

    @Test
    fun `an edit both sides made the same way is applied once`() {
        assertEquals("hello big world", rebase("hello world", "hello big world", "hello big world"))
        assertEquals("hello earth", rebase("hello world", "hello earth", "hello earth"))
    }

    @Test
    fun `an edit both sides made the same way is applied once, wherever the diffs put it`() {
        val base = "one\n\ntwo\n\nthree\n\nfour\n"
        val added = base.replace("two\n", "two\n\nnew\n")
        val more = listOf<(String) -> String>(
            { it }, { "top\n$it" }, { it + "end\n" }, { it.replace("one", "one!") }, { it.replace("four", "4") },
        )
        for (mine in more) for (theirs in more) {
            val expected = if (mine === theirs) mine(added) else mine(theirs(added))
            assertEquals(expected, rebase(base, mine(added), theirs(added)))
        }
        // the hunks as two diffs could have put them
        val behind = listOf(TextSplice(9, 0, "new\n\n"))
        val before = listOf(TextSplice(8, 0, "\nnew\n"))
        assertEquals(base.applySplices(behind), base.applySplices(before))
        listOf(behind, before).forEach { assertEquals(emptyList(), rebaseSplices(base, base.applySplices(behind), base.applySplices(it), serverDiff = it)) }
    }

    @Test
    fun `a deletion both sides made is applied once, wherever the diffs put it`() {
        val base = "same\nsame\nother\n"
        val local = "same\nother\n"
        listOf(0, 5).forEach { assertEquals(emptyList(), rebaseSplices(base, local, local, serverDiff = listOf(TextSplice(it, 5, "")))) }
    }

    @Test
    fun `an edit the server has once does not take two of the user along`() {
        val base = "first line\n\nsecond line\n\nthird line\n"
        val inSecond = base.replace("second", "item\nsecond")
        val inThird = base.replace("third", "item\nthird")
        val inBoth = inSecond.replace("third", "item\nthird")
        // the same text at another place is another edit
        assertEquals(inBoth, rebase(base, inThird, inSecond))
        assertEquals(inBoth, rebase(base, inBoth, inSecond))
    }

    /** `rebaseCases.json` is that of the web client, unchanged */
    @Test
    fun `the cases of the web client give the same texts`() {
        val row = Types.newParameterizedType(Map::class.java, String::class.java, String::class.java)
        val adapter = Moshi.Builder().build().adapter<List<Map<String, String>>>(Types.newParameterizedType(List::class.java, row))
        val cases = adapter.fromJson(javaClass.classLoader!!.getResource("rebaseCases.json")!!.readText())!!
        assertTrue(cases.size >= 155)
        // Words of both that meet are kept apart here, see `toSplices`. One that gives the text of the web client now does not
        // belong here any more.
        val apart = mapOf("random: insert around a replaced end" to "-a 7")
        val names = cases.map { it.getValue("name") }
        assertEquals(emptySet(), apart.keys - names.toSet())
        assertEquals(names.distinct(), names)
        val different = cases.mapNotNull { case ->
            val expected = apart[case.getValue("name")] ?: case.getValue("result")
            if (case.getValue("name") in apart) assertTrue(expected != case.getValue("result"), "$case")
            val result = rebase(case.getValue("base"), case.getValue("mine"), case.getValue("server"))
            if (result == expected) null else "$case\n    but was $result"
        }
        assertTrue(different.isEmpty(), "${different.size} of ${cases.size}:\n" + different.joinToString("\n"))
    }

    @Test
    fun `random edits - what the server lacks is never dropped`() {
        val random = Random(11)
        repeat(3_000) { round ->
            // few different lines, so an edit fits in many places
            val base = List(random.nextInt(1, 8)) { listOf("", "a", "- a").random(random) + "\n" }
            val mine = base.toMutableList()
            repeat(random.nextInt(1, 4)) { mine.add(random.nextInt(mine.size + 1), "M\n") }
            val theirs = base.toMutableList()
            repeat(random.nextInt(0, 4)) { theirs.add(random.nextInt(theirs.size + 1), listOf("M\n", "T\n", "a\n").random(random)) }

            val result = rebase(base.joinToString(""), mine.joinToString(""), theirs.joinToString(""))

            fun String.count(char: Char) = count { it == char }
            val both = mine.count { it == "M\n" } to theirs.count { it == "M\n" }
            assertTrue(result.count('M') in maxOf(both.first, both.second)..both.first + both.second, "round $round: $base $mine $theirs $result")
            assertEquals(theirs.count { it == "T\n" }, result.count('T'), "round $round: $base $mine $theirs $result")
        }
    }

    /** the web client has the same cases: base, local text, text of the server, result */
    @Test
    fun `two versions of the same words stay whole words next to each other`() {
        val cases = listOf(
            listOf("Ich mag Birne.", "Ich mag Kirsche.", "Ich mag Banane.", "Ich mag Kirsche Banane."),
            listOf("Treffen um 10 Uhr", "Treffen um 11 Uhr", "Treffen um 12 Uhr", "Treffen um 11 12 Uhr"),
            listOf("Treffen um zehn Uhr", "Treffen um elf Uhr", "Treffen um zwölf Uhr", "Treffen um elf zwölf Uhr"),
            listOf("Rot und Blau", "Rot und Grün", "Rot und Gelb", "Rot und Grün Gelb"),
            listOf("eins zwei drei", "eins ZWEI DREI", "eins two drei", "eins ZWEI DREI two"),
            listOf("Rot und Blau", "Rot und Grün\nneu", "Rot und Gelb", "Rot und Grün\nneu\nGelb"),
            listOf("a b", "a x b", "a y b", "a x y b"),
            listOf("aa 2026 bb", "AA 2026 BB", "aa 2027 bb", "AA 2027 BB"),
            listOf("Ich mag Birne.", "Ich mag Kirsche.", "Ich mag Kirsche.", "Ich mag Kirsche."),
            listOf("Der hausbau dauert", "Der Hausbau dauert", "Der hausbaus dauert", "Der Hausbaus dauert"),
            listOf("ein Hauzbaj hier", "ein Mauzbaj hier", "ein Hauzbau hier", "ein Mauzbau hier"),
            listOf("ein Birne hier", "ein Kirsche hier", "ein Banane hier", "ein Kirsche Banane hier"),
            listOf("Jahr 2026 war", "Jahr 2016 war", "Jahr 2027 war", "Jahr 2016 2027 war"),
            listOf("Jahr 2026 war", "Jahr 1026 war", "Jahr 2027 war", "Jahr 1027 war"),
            listOf("foo_alt_bar", "foo_neu_bar", "foo_new_bar", "foo_neu new_bar"),
            listOf("Ende. Danach", "Ende! Danach", "Ende? Danach", "Ende!? Danach"),
            listOf("Kostet 10 Euro.", "Kostet 15 Euro.", "Kostet 20 Euro.", "Kostet 15 20 Euro."),
            listOf("Ich mag Birne.", "Ich mag Kirsche.", "Ich mag Kirne.", "Ich mag Kirsche."),
            listOf("Ich mag Birnen.", "Ich mag Birne.", "Ich mag Bananen.", "Ich mag Banane."),
            listOf("Ich mag Birne.", "Ich mag.", "Ich mag Banane.", "Ich mag."),
            listOf("Ich mag Birne.", "Ich mag Kirsche.", "Ich mag .", "Ich mag Kirsche."),
            listOf("zwei und drei", "ALLES", "two und three", "ALLES two three"),
            listOf("zwei und drei", "two und three", "ALLES", "two three ALLES"),
            listOf("abcdef", "aXf", "abcZ Zdef", "aXf abcZ Zdef"),
            listOf("abcdef", "aX", "abf", "aX abf"),
            listOf("a b c", "a c", "X b c", "X c"),
            listOf("der Satz", "mein Satz", "neu der Satz", "neu mein Satz"),
            listOf("eins 😀", "eins 😁", "eins 😂", "eins 😁😂"),
            listOf("Ich mag Birne.", "Ich mag Birne neu.", "Ich mag Banane.", "Ich mag Banane neu."),
            listOf("eine Birne da", "eine Kirsche da", "eine Birnen da", "eine Kirsche Birnen da"),
            listOf("zwei und drei und vier", "ALLES", "two und drei und four\nfive", "ALLES two\nfour\nfive"),
            listOf("zwei und drei", "ALLES", "ALLES und three", "ALLES ALLES three"),
            listOf("eins zwei drei vier", "eins drei vier", "eins X vier", "eins X vier"),
            listOf("abcdef", "aXf", "abcZdef", "aXf abcZdef"),
            listOf("baa", "aaaa", "bbb bba", "aaaa bbb bba"),
            listOf(
                "Zeile 2\nZeile 3 mit Text 3.\n", "Zeile 2\nEtwas anderes.\n", "Zeile 2\nDanach.\nZeile 3 mit Text 3.\n",
                "Zeile 2\nDanach.\nEtwas anderes.\n",
            ),
        )
        val wrong = cases.mapNotNull { (base, local, server, expected) ->
            rebase(base, local, server).takeIf { it != expected }?.let { "$base | $local | $server: $it instead of $expected" }
        }
        assertEquals(emptyList(), wrong)
    }

    @Test
    fun `an edit in a short line stays in it when the lines around it are new`() {
        val base = (1..7).map { "Zeile $it mit Text $it.\n" }
        val server = base.toMutableList().also { it[1] = "Alles neu davor.\n"; it[3] = "Alles neu danach.\n" }
        for (edited in listOf("Zeile 3 mit viel Text 3.\n", "Zeile 3.\n", "Zeile 3 ohne Text 3.\n", "Etwas anderes.\n")) {
            val local = base.toMutableList().also { it[2] = edited }
            val expected = server.toMutableList().also { it[2] = edited }
            assertEquals(expected.joinToString(""), rebase(base.joinToString(""), local.joinToString(""), server.joinToString("")))
        }
    }

    @Test
    fun `random typing - every character of both sides is there`() {
        val random = Random(23)
        // few characters, so that words double and edits touch each other
        fun typed() = String(CharArray(random.nextInt(1, 5)) { "ab \n".random(random) })
        fun String.withTyped(count: Int) = (0 until count).fold(this) { text, _ ->
            val at = random.nextInt(text.length + 1)
            text.substring(0, at) + typed() + text.substring(at)
        }
        repeat(20_000) { round ->
            val base = "".withTyped(random.nextInt(0, 5))
            // some edits reached the server already
            val both = base.withTyped(random.nextInt(0, 2))
            val local = both.withTyped(random.nextInt(0, 3))
            val server = both.withTyped(random.nextInt(0, 3))
            val result = rebase(base, local, server)
            val texts = "round $round: ${listOf(base, local, server, result).map { "<$it>" }}"
            listOf(local, server).forEach { side ->
                // a diff may take a character that stayed for one that was replaced by itself
                val typed = diffForMerge(base, side, deadline = Long.MAX_VALUE)!!.joinToString("") { it.insert }
                assertTrue(result.hasInOrder(typed), "<$typed> is missing, $texts")
            }
        }
    }

    @Test
    fun `several versions in one replaced range are all kept apart`() {
        assertEquals("ALLES\nneu\ntwo three", rebase("zwei und drei", "ALLES\nneu", "two und three"))
        assertEquals("", rebase("Birne", "", ""))
        // a small edit of others goes with a deletion of the text around it
        assertEquals("Ich mag .", rebase("Ich mag Birne.", "Ich mag .", "Ich mag Banane."))
        // a letter outside of the basic plane, and one with a combining mark
        assertEquals("x 𝒳b 𝒳c y", rebase("x 𝒳a y", "x 𝒳b y", "x 𝒳c y"))
        assertEquals("x bu\u0308 cu\u0308 y", rebase("x au\u0308 y", "x bu\u0308 y", "x cu\u0308 y"))
    }

    @Test
    fun `a long word at another word is compared fast`() {
        val long = "aB3".repeat(100_000)
        assertTimeoutPreemptively(Duration.ofSeconds(10)) {
            assertEquals("x $long-Kirne y", rebase("x Birne y", "x $long-Birne y", "x Kirne y"))
        }
    }

    @Test
    fun `a deleted line takes a typo fix of the server inside it along`() {
        val base = "first line\nsecnd line\nthird line\n"
        assertEquals("first line\nthird line\n", rebase(base, "first line\nthird line\n", "first line\nsecond line\nthird line\n"))
    }

    @Test
    fun `a deleted line keeps a sentence the server inserted inside it`() {
        val base = "first line\nsecond line\nthird line\n"
        val server = "first line\nsecond, as the server says, line\nthird line\n"
        assertEquals(server, rebase(base, "first line\nthird line\n", server))
    }

    /** lines that each start with a unique number, of lower case words */
    private fun randomLines(random: Random, count: Int) = MutableList(count) { line ->
        "L$line: " + List(6) { String(CharArray(random.nextInt(3, 8)) { 'a' + random.nextInt(26) }) }.joinToString(" ") + "\n"
    }

    /** replaces one word of the line with [word] */
    private fun String.withWord(random: Random, word: String): String {
        val words = removeSuffix("\n").split(" ").toMutableList()
        words[random.nextInt(1, words.size)] = word
        return words.joinToString(" ") + "\n"
    }

    @Test
    fun `random edits on different lines merge exactly`() {
        val random = Random(5)
        repeat(300) {
            val base = randomLines(random, 30)
            val local = base.toMutableList()
            val server = base.toMutableList()
            val expected = base.toMutableList()
            // lines apart from each other, each edited by one side only
            (0 until 30 step 2).shuffled(random).take(8).forEachIndexed { n, line ->
                val word = if (n % 2 == 0) "LOCAL$n" else "${n}0000"
                val edited = base[line].withWord(random, word)
                (if (n % 2 == 0) local else server)[line] = edited
                expected[line] = edited
            }
            val result = rebase(base.joinToString(""), local.joinToString(""), server.joinToString(""))
            assertEquals(expected.joinToString(""), result)
        }
    }

    @Test
    fun `random overlapping edits keep every server insert of more than a word`() {
        val random = Random(9)
        repeat(300) {
            val base = randomLines(random, 10).joinToString("")
            var server = base
            val serverInserts = List(4) { n -> "[${n}11 ${n}22]" }
            serverInserts.forEach { insert ->
                val at = random.nextInt(server.length + 1)
                server = server.substring(0, at) + insert + server.substring(at)
            }
            var local = base
            val localInserts = List(4) { n -> "<LOCAL$n>" }
            localInserts.forEach { insert ->
                val start = random.nextInt(local.length + 1)
                val end = minOf(local.length, start + random.nextInt(0, 60))
                local = local.substring(0, start) + insert + local.substring(end)
            }
            val result = rebase(base, local, server)
            // a later insert of the same side may have gone into or over an earlier one
            (serverInserts.filter { it in server } + localInserts.filter { it in local }).forEach { assertTrue(it in result, "$it missing in <$result>") }
        }
    }

    @Test
    fun `a replacement keeps a small correction of the server inside it`() {
        assertEquals(
            "Cost is 20 euros each.\n",
            rebase("Price: 10 euro per item.\n", "Cost is 10 euros each.\n", "Price: 20 euro per item.\n"),
        )
        assertEquals("AA 2027 BB\n", rebase("aa 2026 bb\n", "AA 2026 BB\n", "aa 2027 bb\n"))
    }

    @Test
    fun `a rewrite of a big page is rebased within the time budget`() {
        val random = Random(17)
        fun page() = (0 until 8_000).joinToString("") { i ->
            "$i " + String(CharArray(60) { 'a' + random.nextInt(26) }) + "\n"
        }
        val base = page()
        val local = page()
        val server = base.replaceFirst("\n", " and the server\n")
        assertTrue(base.length > 500_000)

        val start = System.nanoTime()
        val result = rebase(base, local, server)
        val ms = (System.nanoTime() - start) / 1_000_000
        assertTrue("and the server" in result)
        // it runs off the main thread, and compares characters for 2 seconds at most
        assertTrue(ms < REBASE_BUDGET_MS / 2, "took $ms ms")
    }

    @Test
    fun `a server fix amid many local line edits stays in place`() {
        val base = (0 until 3000).joinToString("") { "line $it word$it\n" }
        // a change on every line
        val local = (0 until 3000).joinToString("") { "line $it word$it.\n" }
        val server = base.replace("line 1505 word1505\n", "line 1505 FIXED\n")
        val splices = rebaseSplices(base, local, server)!!
        assertTrue(splices.size <= TextDiff.MAX_SPLICES, "${splices.size}")
        val merged = server.applySplices(splices)
        assertTrue("line 1504 word1504.\nline 1505 FIXED.\nline 1506 word1506.\n" in merged, merged.lines()[1505])
        assertTrue("word1505" !in merged)
        assertEquals(local.replace("line 1505 word1505.", "line 1505 FIXED."), merged)
    }

    @Test
    fun `a server fix inside an indent of every line stays in place`() {
        val base = (0 until 2000).joinToString("") { "line $it word$it\n" }
        val local = (0 until 2000).joinToString("") { "  line $it word$it\n" }
        val server = base.replace("line 1000 word1000\n", "line 1000 FIXED\n")
        val splices = rebaseSplices(base, local, server)!!
        assertTrue(splices.size <= TextDiff.MAX_SPLICES, "${splices.size}")
        assertTrue(splices.all { it.deleteCount <= 60 }, "${splices.maxOf { it.deleteCount }}")
        assertEquals(local.replace("line 1000 word1000", "line 1000 FIXED"), server.applySplices(splices))
    }

    @Test
    fun `a rebase out of time gives up instead of merging edits`() {
        val base = (0 until 3000).joinToString("") { "line $it\n" }
        assertEquals(null, rebaseSplices(base, base.replace("line", "LINE"), base, deadline = System.nanoTime() - 1))
    }

    @Test
    fun `words of both that meet are kept apart`() {
        val cases = listOf(
            // into the same blank line, also at the end of the page
            listOf("# Liste\n\nMilch\n", "# Liste\nabc\nMilch\n", "# Liste\nxyz\nMilch\n", "# Liste\nabc\nxyz\nMilch\n"),
            listOf("# Liste\n", "# Liste\nabc", "# Liste\nxyz", "# Liste\nabc\nxyz"),
            listOf("# Liste\n\nMilch\n", "# Liste\nabc\nMilch\n", "# Liste\nxyz\nuvw\nMilch\n", "# Liste\nabc\nxyz\nuvw\nMilch\n"),
            // on a line of its own each
            listOf("Brot\nMilch\n", "Brot\nabc\nMilch\n", "Brot\nxyz\nMilch\n", "Brot\nabc\nxyz\nMilch\n"),
            // at the same place in a line
            listOf("Brot ()\n", "Brot (abc)\n", "Brot (xyz)\n", "Brot (abc xyz)\n"),
            listOf("Brot und Milch", "Brot und abc Milch", "Brot und xyz Milch", "Brot und abc xyz Milch"),
            // what someone typed into a blank line that I deleted keeps its line
            listOf("Brot\n\nMilch\n", "Brot\nMilch\n", "Brot\nxyz\nMilch\n", "Brot\nxyz\nMilch\n"),
            listOf("Brot\n\nMilch\n", "Brot\nMilch\n", "Brot\nxyz uvw\nMilch\n", "Brot\nxyz uvw\nMilch\n"),
            listOf("Milch\n11\n\n", "Milch\n", "Milch\n11\nxyz\n", "Milch\nxyz\n"),
            listOf("Brot\n\nMilch 12\n", "Brot abc\ndef Milch 12\n", "Brot\nxyz\nMilch 12\n", "Brot abc\ndef xyz\nMilch 12\n"),
            listOf("Brot\n\n* Milch\n", "Brot\n* Milch\n", "Brot\nxyz\n* Milch\n", "Brot\nxyz\n* Milch\n"),
            listOf("Mo\n\n\n\n\n* Tee\n", "Mo\n\n\n\n* Tee\n", "Mo 5\n\n\nitfp3\n* Tee\n", "Mo 5\n\n\nitfp3\n* Tee\n"),
            listOf("Brot\n\n## Mo\n", "Brot\n## Mo\n", "Brot\nxyz\n## Mo\n", "Brot\nxyz\n## Mo\n"),
            // and what I typed into one that someone else deleted
            listOf("Brot\n\nMilch\n", "Brot\nabc\nMilch\n", "Brot\nMilch\n", "Brot\nabc\nMilch\n"),
        )
        assertEquals(cases.map { it[3] }, cases.map { (base, local, server) -> rebase(base, local, server) })
    }

    @Test
    fun `text that belongs together is not separated`() {
        val cases = listOf(
            listOf("Garten 6", "Garten 67", "Garten 65", "Garten 675"),
            listOf("Milch", "Hafermilch", "Milch und Brot", "Hafermilch und Brot"),
            listOf("Milch", "Milchreis", "Vollmilch\nMilch", "Vollmilch\nMilchreis"),
            listOf("`my_var`\n", "`my_long_var`\n", "`my_var` neu\n", "`my_long_var` neu\n"),
            listOf("[a](foo.md) b\n", "[a](foobar.md) b\n", "[a](foo.md) c\n", "[a](foobar.md) c\n"),
            listOf("bü\n", "ü\nü\n", "abü\n", "aü\nü\n"),
            listOf("üb", "ü", "üb1", "ü1"),
            listOf("ab cd ef\n", "abcd ef\n", "ab cd efg\n", "abcd efg\n"),
        )
        assertEquals(cases.map { it[3] }, cases.map { (base, local, server) -> rebase(base, local, server) })
    }

    @Test
    fun `the letters of a deleted or moved line are not taken from a word that someone typed`() {
        val base = "start\nzwei\ndrei\n"
        val server = "start\nzwei\ndrei zdrueiic\n"
        // the letters of "drei" are in the typed word
        assertEquals(server, rebase(base, "start\nzwei\n", server))
        for (local in listOf("drei\nstart\nzwei\n", "start\ndrei\nzwei\n", "start\nzwei\nabcdefgh\n")) {
            assertTrue("zdrueiic" in rebase(base, local, server).split(Regex("\\s")), local)
        }
    }

    @Test
    fun `what someone else took away stays away when both deleted the same line`() {
        val cases = listOf(
            // a heading, an indent, a list mark, marks around words, and a full stop
            listOf("# A\n## Mo\nTee\nErledigt\n", "# A\n## Mo\nTee kochen\n", "# A\nMo\nTee\n", "# A\nMo\nTee kochen\n"),
            listOf("- A\n  - B\nErledigt\n", "- A\n  - B neu\n", "- A\n- B\n", "- A\n- B neu\n"),
            listOf("- A\n- B\n- Erledigt\n", "- A\n- B neu\n", "A\n- B\n", "A\n- B neu\n"),
            listOf("~~A~~\nB\nErledigt\n", "~~A~~\nB neu\n", "A\nB\n", "A\nB neu\n"),
            listOf("**Obst** kaufen\nBrot\n", "**Obst** kaufen heute\n", "Obst kaufen\n", "Obst kaufen heute\n"),
            listOf("Ende.\nB\nErledigt\n", "Ende.\nB neu\n", "Ende\nB\n", "Ende\nB neu\n"),
            // a line break in a paragraph, by two spaces
            listOf("A  \nB\nErledigt\n", "A  \nB neu\n", "A\nB\n", "A\nB neu\n"),
            // a rule and a blank line
            listOf("A\n---\nB\nErledigt\n", "A\n---\nB neu\n", "A\nB\n", "A\nB neu\n"),
            listOf("A\nB\n\nC\nErledigt\n", "A\nB\n\nC neu\n", "A\nB\nC\n", "A\nB\nC neu\n"),
        )
        assertEquals(cases.map { it[3] }, cases.map { (base, local, server) -> rebase(base, local, server) })
    }

    @Test
    fun `a line that is there twice stays deleted where someone else deleted it`() {
        val base = "## Mo\nMilch\n## Di\nMilch\nEier\n"
        // both deleted a "Milch", but not the same one
        assertEquals("## Mo\n## Di\nEier kochen\n", rebase(base, "## Mo\nMilch\n## Di\nEier kochen\n", "## Mo\n## Di\nMilch\nEier\n"))
        // both of two rules, of which I only deleted one
        assertEquals("A neu\n", rebase("---\n---\nA\nWeg\n", "---\nA neu\n", "A\n"))
        // the same one, which the server got from me
        assertEquals("## Mo\n## Di\nMilch\nEier kochen\n", rebase(base, "## Mo\n## Di\nMilch\nEier kochen\n", "## Mo\n## Di\nMilch\nEier\n"))
    }

    @Test
    fun `my edits after a deletion that the server got are the result`() {
        val base = "A\n\nErledigt.\n\nB\n\nC\n"
        val server = "A\n\nB\n\nC\n"
        for (local in listOf("A\n\nB neu\n\nC\n", "A\n\nBrot.\n\nB\n\nC\n", "A\n\n\nB\n\nC\n", "A\n\nB\n\nC\n\nD.\n")) {
            assertEquals(local, rebase(base, local, server))
        }
    }

    @Test
    fun `an edit in one of several equal lines counts once when the server has it`() {
        val head = "| Tag | Essen |\n|---|---|\n"
        val row = "|  |  |\n"
        val cases = listOf(
            listOf(head + row.repeat(3), "$head| Mo | Suppe |\n$row| Mi | Reis |\n", "$head$row$row| Mi | Reis |\n"),
            listOf(head + row.repeat(4), "$head| Mo | Suppe |\n$row$row| Do | Reis |\n", "$head$row$row$row| Do | Reis |\n"),
            listOf("Di\nBrot kaufen\nBrot kaufen\nMo\nEnde\n", "Do\nBrot kaufen\nkaufen\nMo\nneu\nEnde\n", "Do\nBrot kaufen\nkaufen\nMo\nEnde\n"),
            // the blank line is above a new line now
            listOf("\n\n\n---\nTee\n\nEnde\n", "Mo\n\n\n**---**\nTee\n\nneu\nEnde\n", "\n\n\n**---**\nTee\n\nneu\nEnde\n"),
            listOf("Milch\n".repeat(4), "Milch x\nMilch\nMilch\nneu\n", "Milch\nMilch\nMilch\nneu\n"),
            listOf("- [ ] \n".repeat(4), "- [ ] Tee\n- [ ] \n- [ ] \n- [ ] Brot\n", "- [ ] \n- [ ] \n- [ ] \n- [ ] Brot\n"),
        )
        assertEquals(cases.map { it[1] }, cases.map { (base, local, server) -> rebase(base, local, server) })
    }

    @Test
    fun `an equal line that stays is not taken for one that the server got the deletion of`() {
        val cases = listOf(
            listOf("- [ ] Milch\n- [ ] Brot\n- [ ] Milch\n- [ ] Milch\n", "- [ ] Milch\n", "- [ ] Milch\n- [ ] Milch\n"),
            listOf("- Milch\nBrot\n- Milch\n\n## Di\n", "- Milch\nEier\n", "- Milch\n\n## Di\n"),
        )
        assertEquals(cases.map { it[1] }, cases.map { (base, local, server) -> rebase(base, local, server) })
    }

    @Test
    fun `what someone else took out of a line that I changed as well stays away`() {
        val cases = listOf(
            listOf("- [ ] **A** b\nC\n", "- [x] **A** b\nC neu\n", "- [x] A b\nC\n", "- [x] A b\nC neu\n"),
            listOf("- A\n  - [ ] B\nC\n", "- A\n  - [x] B\nC neu\n", "- A\n- [x] B\nC\n", "- A\n- [x] B\nC neu\n"),
        )
        assertEquals(cases.map { it[3] }, cases.map { (base, local, server) -> rebase(base, local, server) })
    }
}
