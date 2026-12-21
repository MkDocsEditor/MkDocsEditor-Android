package de.markusressel.mkdocsrestclient.sync.automerge

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlin.test.Test
import kotlin.test.assertEquals

@OptIn(ExperimentalCoroutinesApi::class)
class GatedConnectorTest {

    @Test
    fun `without anything to wait for the connect happens within the call`() {
        val scope = TestScope(UnconfinedTestDispatcher())
        val connector = GatedConnector(scope, ConnectGate.OPEN)
        var connects = 0

        connector.connect { connects++ }

        assertEquals(1, connects)
    }

    @Test
    fun `every connect waits for the gate, reconnects too`() {
        val scope = TestScope(StandardTestDispatcher())
        var gate = CompletableDeferred<Unit>()
        var waits = 0
        val connector = GatedConnector(scope) {
            waits++
            gate.await()
        }
        var connects = 0

        connector.connect { connects++ }
        scope.runCurrent()
        assertEquals(0, connects)
        gate.complete(Unit)
        scope.runCurrent()
        assertEquals(1, connects)

        gate = CompletableDeferred()
        connector.connect { connects++ }
        scope.runCurrent()
        assertEquals(1, connects)
        gate.complete(Unit)
        scope.runCurrent()
        assertEquals(2, connects)
        assertEquals(2, waits)
    }

    @Test
    fun `a disconnect drops a connect that still waits`() {
        val scope = TestScope(StandardTestDispatcher())
        val gate = CompletableDeferred<Unit>()
        val connector = GatedConnector(scope) { gate.await() }
        var connects = 0

        connector.connect { connects++ }
        scope.runCurrent()
        connector.cancel()
        gate.complete(Unit)
        scope.runCurrent()

        assertEquals(0, connects)
    }

    @Test
    fun `a failing gate never keeps the text from syncing`() {
        val scope = TestScope(UnconfinedTestDispatcher())
        val connector = GatedConnector(scope) { throw IllegalStateException("broken") }
        var connects = 0

        connector.connect { connects++ }

        assertEquals(1, connects)
    }
}
