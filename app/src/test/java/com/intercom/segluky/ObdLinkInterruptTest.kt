package com.intercom.segluky

import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Regresion del cierre de app al parar el monitor con el adaptador OBD en
 * reconexion: el `Thread.sleep` entre reintentos lanzaba `InterruptedException`
 * y el hilo `obd-link` tumbaba el proceso.
 */
class ObdLinkInterruptTest {

    @Test
    fun `la espera de reconexion no propaga InterruptedException`() {
        var thrown: Throwable? = null
        val thread = Thread {
            Thread.currentThread().interrupt()
            try {
                ObdLinkController.sleepUnlessStopped(5_000L)
            } catch (error: Throwable) {
                thrown = error
            }
        }
        thread.start()
        thread.join(5_000L)
        assertFalse("la espera debe terminar al interrumpirse", thread.isAlive)
        assertNull("no debe escapar ninguna excepcion", thrown)
    }
}
