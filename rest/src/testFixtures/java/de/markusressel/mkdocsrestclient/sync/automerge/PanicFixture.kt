package de.markusressel.mkdocsrestclient.sync.automerge

import org.automerge.SyncState
import java.util.Base64

/**
 * A sync message that makes automerge-java 0.0.9 panic in a document with [STATE]: a change in it has a flipped byte and
 * the right checksum. Found by trying random bytes. No server sends it, it stands for the bugs of Automerge that do this.
 */
object PanicFixture {
    /** the saved document, base64 */
    const val STATE = "hW9Kg1JhgDsAqQEBEKJw6HEH9mFzITP71fA3K1cBoc+kgmpgiI2gG4vmTXsnpvOxwlc+GSXnPluof47JEkgGAQIDAhMCIwJAAlYCDAEEAgQRBB" +
        "MHFQshAiMCNAJCBFYEVxSAAQJ/AH8BfxV/AH8AfwcAARQAAAEUAQACEwAAAX4AAhIBfwdjb250ZW50ABQVABUBARR/BBQBfwAUFmFiYyBhYmMg" +
        "YWJjIGFiYyBhYmMgFQAA"

    /** the sync message, base64 */
    const val MESSAGE = "QwFREw8kfujWWayv6YbaX979huPVa3poTHsUhSvDeoD4HgABAaHPpIJqYIiNoBuL5k17J6bzscJXPhkl5z5bqH+OyRJIBQEKBwKCAe8BhW9Kg0" +
        "bdriIA5AECEGalpczCyeWBKKDMS75qDQoQonDocQf2YXMhM/vV8DcrVwFREw8kfujWWayv6YbaX979huPVa3poTHsUhSvDeoD4HgcBAwMDEwMj" +
        "AkADQwJWAg4BBAIEEQgTCRULIQYjBzQCQgRWBlcXgAEGgQECgwECfgEAfgEAfhUDAgB+AAF/AAIHAAEWAQABFgEAAn8AAAETAZYBfAAWagISAX" +
        "8HY29udGVudAAWfwECABQBfAEVAWsTAQEWfwQWAX0AFiYUFnHDqWFiYyBhYmMgYWJjIGFiYyBhYmMgAwB/ARMAfwB/GAECAQI="

    /** Breaks a document with [STATE] and the sync state, as the message of a server would */
    fun panic(document: AutomergeTextDocument, syncState: SyncState = SyncState()): Throwable {
        document.generateSyncMessage(syncState)
        val panic = runCatching { document.receiveSyncMessage(syncState, Base64.getDecoder().decode(MESSAGE)) }.exceptionOrNull()
        check(panic?.isAutomergePanic() == true) { "Automerge did not panic: $panic" }
        return panic
    }
}
