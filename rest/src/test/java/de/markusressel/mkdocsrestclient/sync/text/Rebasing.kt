package de.markusressel.mkdocsrestclient.sync.text

/** @return [local], with its edits since [base], on top of [server] */
internal fun rebase(base: String, local: String, server: String) = server.applySplices(rebaseSplices(base, local, server)!!)

/** Numbers from 0 up to a limit, the same ones for the same seed, and as in the tests of the web client (rebase.spec.ts) */
internal class RandomNumbers(seed: Int) {
    private var state = seed + 1

    operator fun invoke(limit: Int): Int {
        state = (state xor (state ushr 15)) * 0x2c1b3c6d + 0x6d2b79f5
        val mixed = (state xor (state ushr 12)) * 0x297a2d39
        return ((mixed xor (mixed ushr 15)).toUInt() % limit.toUInt()).toInt()
    }

    fun <T> of(list: List<T>): T = list[this(list.size)]
}

/** @return whether all characters of [part] are in this text, in the same order */
internal fun String.hasInOrder(part: String): Boolean {
    var at = 0
    forEach { if (at < part.length && it == part[at]) at++ }
    return at == part.length
}

/** @return these lines with [added] at [at], in place of [count] of them */
internal fun List<String>.put(at: Int, count: Int, vararg added: String): List<String> =
    subList(0, minOf(at, size)) + added + drop(at + count)

internal fun List<String>.toPage(): String = joinToString("") { "$it\n" }
