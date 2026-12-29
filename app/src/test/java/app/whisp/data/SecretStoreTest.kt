// SPDX-License-Identifier: LGPL-3.0-or-later
package app.whisp.data

import app.whisp.testing.TestWhispEnv
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class SecretStoreTest {
    @Test
    fun generationPreventsClearCacheRaceRepopulation() {
        val enteredDecrypt = CountDownLatch(1)
        val allowFinish = CountDownLatch(1)
        val decryptCalls = AtomicInteger(0)
        val store =
            object : SecretStore() {
                override fun encrypt(value: String): String = "enc:$value"

                override fun decrypt(value: String): String {
                    val call = decryptCalls.incrementAndGet()
                    if (call == 1) {
                        enteredDecrypt.countDown()
                        assertTrue(allowFinish.await(5, TimeUnit.SECONDS))
                    }
                    return value.removePrefix("enc:")
                }
            }
        val source = SourceEntity("s1", "NAS", "smb", "smb://nas/share/", "u", "enc:secret-pw")
        val worker = Thread { assertEquals("secret-pw", store.decryptCached(source)) }
        worker.start()
        assertTrue(enteredDecrypt.await(5, TimeUnit.SECONDS))
        store.clearCache()
        allowFinish.countDown()
        worker.join(5_000)

        assertEquals("secret-pw", store.decryptCached(source))
        assertEquals(2, decryptCalls.get())
    }

    @Test
    fun sourceRegistryEvictsAsmrAndSensitiveCachesOnLogoutOrLock() =
        runTest(StandardTestDispatcher()) {
            val env = TestWhispEnv.create(this)
            try {
                val id = env.library.addAsmrOne("ASMR", "https://api.asmr.one/", "secret-token")
                val source = env.library.dao.source(id)!!
                val firstClient = env.sources.asmrClient(source)

                env.library.logoutAsmrOne(id)
                val loggedOutSource = env.library.dao.source(id)!!
                assertTrue(loggedOutSource.secret.isEmpty())
                val secondClient = env.sources.asmrClient(loggedOutSource)
                assertNotSame(firstClient, secondClient)

                env.sources.clearSensitiveCaches()
                val thirdClient = env.sources.asmrClient(loggedOutSource)
                assertNotSame(secondClient, thirdClient)
            } finally {
                env.close()
            }
        }
}
