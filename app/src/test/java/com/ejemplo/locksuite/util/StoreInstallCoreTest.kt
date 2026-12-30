package com.ejemplo.locksuite.util

import com.ejemplo.locksuite.util.StoreInstallCore.EnqueueResult
import com.ejemplo.locksuite.util.StoreInstallCore.Phase
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/** 19/11/2026 (B.125, T4) — una instalación a la vez y que sobreviva a quien la mira. */
class StoreInstallCoreTest {

    private fun core() = StoreInstallCore(CoroutineScope(SupervisorJob() + Dispatchers.IO))

    @Test fun noDuplicaInstalaciones() {
        val c = core()
        val gate = CompletableDeferred<Unit>()
        val corridas = AtomicInteger(0)
        val terminado = CountDownLatch(1)
        assertTrue(c.start("com.fondos", { corridas.incrementAndGet(); gate.await(); null }, { terminado.countDown() }))
        // Mientras corre, otra (igual o distinta) se rechaza y no corre nada.
        assertFalse(c.start("com.fondos", { corridas.incrementAndGet(); null }, { }))
        assertFalse(c.start("com.otra", { corridas.incrementAndGet(); null }, { }))
        assertTrue(c.isBusy())
        gate.complete(Unit)
        assertTrue(terminado.await(5, TimeUnit.SECONDS))
        assertEquals(1, corridas.get())
    }

    @Test fun laInstalacionSigueAunqueSeCancelaQuienLaMira() {
        // «Quien la mira» es otro scope (la pantalla): cancelarlo no toca la instalación.
        val c = core()
        val pantalla = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val gate = CompletableDeferred<Unit>()
        var resultado: String? = "sin terminar"
        val terminado = CountDownLatch(1)
        c.start("com.fondos", { gate.await(); null }, { resultado = it; terminado.countDown() })
        pantalla.cancel() // la pantalla se fue
        gate.complete(Unit)
        assertTrue(terminado.await(5, TimeUnit.SECONDS))
        assertNull("terminó bien, sin 'left the composition'", resultado)
    }

    @Test fun elProgresoSeLeeDesdeElEstadoYAlTerminarVuelveAVacio() {
        runBlocking {
            val c = core()
            val vioProgreso = CompletableDeferred<Int>()
            val seguir = CompletableDeferred<Unit>()
            val terminado = CountDownLatch(1)
            c.start("com.fondos", { report -> report(42); vioProgreso.complete(c.state.value.progress); seguir.await(); null }, { terminado.countDown() })
            assertEquals(42, withTimeout(5_000) { vioProgreso.await() })
            assertEquals("com.fondos", c.state.value.key)
            seguir.complete(Unit)
            assertTrue(terminado.await(5, TimeUnit.SECONDS))
            assertNull(c.state.value.key)
        }
    }

    @Test fun unaExcepcionSeConvierteEnTextoYLiberaLaCompuerta() {
        val c = core()
        var err: String? = null
        val terminado = CountDownLatch(1)
        c.start("a", { throw IllegalStateException("se cayó la red") }, { err = it; terminado.countDown() })
        assertTrue(terminado.await(5, TimeUnit.SECONDS))
        assertEquals("se cayó la red", err)
        // Y se puede volver a instalar.
        val otra = CountDownLatch(1)
        assertTrue(c.start("b", { null }, { otra.countDown() }))
        assertTrue(otra.await(5, TimeUnit.SECONDS))
    }

    @Test fun elProgresoSeAcotaA0_100() {
        runBlocking {
            val c = core()
            val visto = CompletableDeferred<Int>()
            val seguir = CompletableDeferred<Unit>()
            c.start("a", { report -> report(250); visto.complete(c.state.value.progress); seguir.await(); null }, { })
            assertEquals(100, withTimeout(5_000) { visto.await() })
            seguir.complete(Unit)
        }
    }

    @Test fun enqueueCorreEnOrdenFifoYExponeColaEnEstado() {
        runBlocking {
            val c = core()
            val gate1 = CompletableDeferred<Unit>()
            val orden = Collections.synchronizedList(ArrayList<String>())
            val doneAll = CountDownLatch(3)

            assertEquals(
                EnqueueResult.STARTED,
                c.enqueue("app1", { _, _, _ -> gate1.await(); orden.add("app1"); null }) { _, _ -> doneAll.countDown() }
            )
            assertEquals(
                EnqueueResult.QUEUED,
                c.enqueue("app2", { _, _, _ -> orden.add("app2"); null }) { _, _ -> doneAll.countDown() }
            )
            assertEquals(
                EnqueueResult.QUEUED,
                c.enqueue("app3", { _, _, _ -> orden.add("app3"); null }) { _, _ -> doneAll.countDown() }
            )

            assertEquals("app1", c.state.value.key)
            assertEquals(listOf("app2", "app3"), c.state.value.queuedKeys)

            gate1.complete(Unit)
            assertTrue(doneAll.await(5, TimeUnit.SECONDS))
            assertEquals(listOf("app1", "app2", "app3"), orden)
            assertNull(c.state.value.key)
            assertTrue(c.state.value.queuedKeys.isEmpty())
        }
    }

    @Test fun enqueueDeduplicaActivoYEncolado() {
        val c = core()
        val gate = CompletableDeferred<Unit>()
        val done = CountDownLatch(2)

        assertEquals(EnqueueResult.STARTED, c.enqueue("app1", { _, _, _ -> gate.await(); null }) { _, _ -> done.countDown() })
        assertEquals(EnqueueResult.ALREADY_ACTIVE_OR_QUEUED, c.enqueue("app1", { _, _, _ -> null }) { _, _ -> })
        assertEquals(EnqueueResult.QUEUED, c.enqueue("app2", { _, _, _ -> null }) { _, _ -> done.countDown() })
        assertEquals(EnqueueResult.ALREADY_ACTIVE_OR_QUEUED, c.enqueue("app2", { _, _, _ -> null }) { _, _ -> })

        gate.complete(Unit)
        assertTrue(done.await(5, TimeUnit.SECONDS))
    }

    @Test fun cancelarEnColaSacaSinInterrumpirLaActiva() {
        val c = core()
        val gate1 = CompletableDeferred<Unit>()
        val done1 = CountDownLatch(1)
        val app2Cancelled = AtomicBoolean(false)
        val app2Ran = AtomicBoolean(false)
        val done2 = CountDownLatch(1)

        assertEquals(EnqueueResult.STARTED, c.enqueue("app1", { _, _, _ -> gate1.await(); null }) { _, _ -> done1.countDown() })
        assertEquals(EnqueueResult.QUEUED, c.enqueue("app2", { _, _, _ -> app2Ran.set(true); null }) { _, cancelled ->
            app2Cancelled.set(cancelled)
            done2.countDown()
        })

        assertTrue(c.cancel("app2"))
        assertTrue(done2.await(5, TimeUnit.SECONDS))
        assertTrue(app2Cancelled.get())
        assertFalse(app2Ran.get())
        assertEquals("app1", c.state.value.key)
        assertTrue(c.state.value.queuedKeys.isEmpty())

        gate1.complete(Unit)
        assertTrue(done1.await(5, TimeUnit.SECONDS))
    }

    @Test fun cancelarActivaLlamaOnCancelYAvanzaALaSiguiente() {
        val c = core()
        val gate1 = CompletableDeferred<Unit>()
        val onCancelCalled = AtomicBoolean(false)
        val sawCancelled = AtomicBoolean(false)
        val done1 = CountDownLatch(1)
        val done2 = CountDownLatch(1)

        c.enqueue(
            key = "app1",
            work = { _, _, isCancelled ->
                gate1.await()
                sawCancelled.set(isCancelled())
                null
            },
            onCancel = { onCancelCalled.set(true) },
            onFinished = { _, cancelled ->
                sawCancelled.set(cancelled)
                done1.countDown()
            }
        )
        c.enqueue("app2", { _, _, _ -> null }) { _, cancelled ->
            assertFalse(cancelled)
            done2.countDown()
        }

        assertTrue(c.cancel("app1"))
        assertTrue(onCancelCalled.get())
        assertTrue(done1.await(5, TimeUnit.SECONDS))
        assertTrue(sawCancelled.get())
        assertTrue(done2.await(5, TimeUnit.SECONDS))
        assertNull(c.state.value.key)
    }

    /** Cancelar antes de que la corrutina llegara a correr dejaba la tienda trabada. */
    @Test fun cancelarAntesDeArrancarNoTrabaLaCola() {
        val pendientes = java.util.ArrayDeque<Runnable>()
        val despachador = object : kotlinx.coroutines.CoroutineDispatcher() {
            override fun dispatch(context: kotlin.coroutines.CoroutineContext, block: Runnable) {
                pendientes.addLast(block)
            }
        }
        val c = StoreInstallCore(kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + despachador))
        val fin = mutableListOf<String>()
        c.enqueue("app1", { _, _, _ -> fin += "corrió app1"; null }) { _, cancelled -> fin += "app1 $cancelled" }
        c.enqueue("app2", { _, _, _ -> null }) { _, cancelled -> fin += "app2 $cancelled" }

        assertTrue(c.cancel("app1"))
        while (pendientes.isNotEmpty()) pendientes.removeFirst().run()

        assertEquals(listOf("app1 true", "app2 false"), fin)
        assertNull(c.state.value.key)
        assertFalse(c.isBusy())
    }

    @Test fun cancelAllLimpiaColaYActivaYActualizaFase() {
        runBlocking {
            val c = core()
            val gate1 = CompletableDeferred<Unit>()
            val phaseObserved = CompletableDeferred<Phase>()
            val doneAll = CountDownLatch(3)

            c.enqueue(
                key = "app1",
                work = { _, reportPhase, _ ->
                    reportPhase(Phase.INSTALLING)
                    phaseObserved.complete(c.state.value.phase)
                    gate1.await()
                    null
                },
                onFinished = { _, _ -> doneAll.countDown() }
            )
            c.enqueue("app2", { _, _, _ -> null }) { _, _ -> doneAll.countDown() }
            c.enqueue("app3", { _, _, _ -> null }) { _, _ -> doneAll.countDown() }

            assertEquals(Phase.INSTALLING, withTimeout(5_000) { phaseObserved.await() })
            assertEquals(3, c.cancelAll())
            assertTrue(doneAll.await(5, TimeUnit.SECONDS))
            assertNull(c.state.value.key)
            assertEquals(Phase.IDLE, c.state.value.phase)
            assertTrue(c.state.value.queuedKeys.isEmpty())
        }
    }
}
