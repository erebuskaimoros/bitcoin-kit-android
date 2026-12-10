package io.horizontalsystems.dogecoinkit

import com.eclipsesource.json.Json
import com.eclipsesource.json.JsonArray
import com.eclipsesource.json.JsonObject
import com.eclipsesource.json.JsonValue
import io.horizontalsystems.bitcoincore.apisync.HsApi
import io.horizontalsystems.bitcoincore.apisync.blockchair.BlockchairApi
import io.horizontalsystems.bitcoincore.apisync.blockchair.BlockchairApiSyncer
import io.horizontalsystems.bitcoincore.apisync.blockchair.BlockchairLastBlockProvider
import io.horizontalsystems.bitcoincore.apisync.blockchair.BlockchairTransport
import io.horizontalsystems.bitcoincore.apisync.model.BlockHeaderItem
import io.horizontalsystems.bitcoincore.apisync.model.TransactionItem
import io.horizontalsystems.bitcoincore.blocks.Blockchain
import io.horizontalsystems.bitcoincore.core.IApiSyncerListener
import io.horizontalsystems.bitcoincore.core.IApiTransactionProvider
import io.horizontalsystems.bitcoincore.core.IPublicKeyManager
import io.horizontalsystems.bitcoincore.core.IStorage
import io.horizontalsystems.bitcoincore.managers.ApiManager
import io.horizontalsystems.bitcoincore.managers.ApiManagerException
import io.horizontalsystems.bitcoincore.managers.ApiSyncStateManager
import io.horizontalsystems.bitcoincore.managers.IRestoreKeyConverter
import io.horizontalsystems.bitcoincore.models.PublicKey
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.mockito.Mockito.mock
import org.mockito.Mockito.never
import org.mockito.Mockito.verify
import org.mockito.Mockito.`when`
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

class BlockchairApiRobustnessTest {

    @After
    fun tearDown() {
        HsApi.apiKey = null
    }

    private fun fastApi(
        chainId: String,
        transport: BlockchairTransport,
        maxAttempts: Int = 4,
    ) = BlockchairApi(
        chainId = chainId,
        transport = transport,
        requestSpacingMs = 5L,
        retryBaseDelayMs = 5L,
        maxAttempts = maxAttempts,
    )

    @Test
    fun `address dashboard 404 retries and fails instead of returning empty`() {
        var attempts = 0
        val api = fastApi("bitcoin", object : BlockchairTransport {
            override fun get(resource: String): JsonValue {
                attempts++
                throw ApiManagerException.Http404Exception
            }

            override fun post(resource: String, body: String): JsonValue = Json.NULL
        })

        try {
            api.transactions(listOf("bc1qtest"), null)
            fail("Expected Http404Exception to propagate instead of silently returning empty history")
        } catch (_: ApiManagerException.Http404Exception) {
            assertEquals(4, attempts)
        }
    }

    @Test
    fun `block dashboard 404 retries and fails instead of returning empty`() {
        var attempts = 0
        val api = fastApi("dogecoin", object : BlockchairTransport {
            override fun get(resource: String): JsonValue {
                attempts++
                throw ApiManagerException.Http404Exception
            }

            override fun post(resource: String, body: String): JsonValue = Json.NULL
        })

        try {
            api.blockHashes(listOf(100))
            fail("Expected Http404Exception to propagate instead of silently returning empty map")
        } catch (_: ApiManagerException.Http404Exception) {
            assertEquals(4, attempts)
        }
    }

    @Test
    fun `transient 404 recovers on retry and preserves history`() {
        var attempts = 0
        val api = fastApi("bitcoin", object : BlockchairTransport {
            override fun get(resource: String): JsonValue {
                attempts++
                if (attempts < 3) {
                    throw ApiManagerException.Http404Exception
                }
                return JsonObject().add(
                    "data",
                    JsonObject()
                        .add("addresses", JsonObject().add("bc1qtest", JsonObject().add("script_hex", "0014abcd")))
                        .add(
                            "transactions",
                            JsonArray().add(
                                JsonObject()
                                    .add("hash", "tx1")
                                    .add("block_id", 800_000)
                                    .add("balance_change", 50_000)
                                    .add("address", "bc1qtest")
                            )
                        )
                )
            }

            override fun post(resource: String, body: String): JsonValue = Json.NULL
        })

        val txs = api.transactions(listOf("bc1qtest"), null)

        assertEquals(3, attempts)
        assertEquals(1, txs.size)
        assertEquals(800_000, txs.single().blockHeight)
    }

    @Test
    fun `concurrent requests across chains are serialized on shared executor`() {
        val inFlight = AtomicInteger(0)
        val maxConcurrent = AtomicInteger(0)

        fun transport(): BlockchairTransport = object : BlockchairTransport {
            override fun get(resource: String): JsonValue {
                val active = inFlight.incrementAndGet()
                maxConcurrent.accumulateAndGet(active, Math::max)
                try {
                    Thread.sleep(25)
                    return JsonObject().add(
                        "data",
                        JsonObject()
                            .add("addresses", JsonObject())
                            .add("transactions", JsonArray())
                    )
                } finally {
                    inFlight.decrementAndGet()
                }
            }

            override fun post(resource: String, body: String): JsonValue = Json.NULL
        }

        val btcApi = fastApi("bitcoin", transport())
        val dogeApi = fastApi("dogecoin", transport())
        val pool = Executors.newFixedThreadPool(2)
        try {
            val startGate = CountDownLatch(1)
            val f1 = pool.submit {
                startGate.await()
                btcApi.transactions(listOf("bc1q1"), null)
            }
            val f2 = pool.submit {
                startGate.await()
                dogeApi.transactions(listOf("D1"), null)
            }
            startGate.countDown()
            f1.get(5, TimeUnit.SECONDS)
            f2.get(5, TimeUnit.SECONDS)
            assertEquals(1, maxConcurrent.get())
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun `api syncer ignores concurrent sync calls while scanning`() {
        val storage = mock(IStorage::class.java)
        val restoreKeyConverter = mock(IRestoreKeyConverter::class.java)
        val lastBlockProvider = mock(BlockchairLastBlockProvider::class.java)
        val publicKeyManager = mock(IPublicKeyManager::class.java)
        val blockchain = mock(Blockchain::class.java)
        val apiSyncStateManager = mock(ApiSyncStateManager::class.java)

        val key = PublicKey().apply { path = "0/0/0" }
        `when`(storage.getPublicKeys()).thenReturn(listOf(key))
        `when`(restoreKeyConverter.keysForApiRestore(key)).thenReturn(listOf("addr1"))
        `when`(apiSyncStateManager.restored).thenReturn(false)
        `when`(lastBlockProvider.lastBlockHeader()).thenReturn(BlockHeaderItem(ByteArray(32), 100, 1_700_000_000L))

        val scanStarted = CountDownLatch(1)
        val allowFinish = CountDownLatch(1)
        val firstScanCompleted = CountDownLatch(1)
        val secondScanCompleted = CountDownLatch(1)
        val scanCount = AtomicInteger(0)

        val provider = object : IApiTransactionProvider {
            override fun transactions(addresses: List<String>, stopHeight: Int?): List<TransactionItem> {
                val count = scanCount.incrementAndGet()
                if (count == 1) {
                    scanStarted.countDown()
                    assertTrue(allowFinish.await(5, TimeUnit.SECONDS))
                }
                return emptyList()
            }
        }

        val syncer = BlockchairApiSyncer(
            storage = storage,
            restoreKeyConverter = restoreKeyConverter,
            transactionProvider = provider,
            lastBlockProvider = lastBlockProvider,
            publicKeyManager = publicKeyManager,
            blockchain = blockchain,
            apiSyncStateManager = apiSyncStateManager,
        )
        syncer.listener = object : IApiSyncerListener {
            override fun onSyncSuccess() {
                if (firstScanCompleted.count > 0) {
                    firstScanCompleted.countDown()
                } else {
                    secondScanCompleted.countDown()
                }
            }
            override fun onSyncFailed(error: Throwable) = fail("Unexpected sync failure: $error")
            override fun onTransactionsFound(count: Int) = Unit
        }

        syncer.sync()
        assertTrue(scanStarted.await(5, TimeUnit.SECONDS))

        // Concurrent sync calls while scan is active must be ignored
        syncer.sync()
        syncer.sync()

        allowFinish.countDown()
        assertTrue(firstScanCompleted.await(5, TimeUnit.SECONDS))
        assertEquals(1, scanCount.get())

        // After completion, a subsequent sync must be allowed to run
        syncer.sync()
        assertTrue(secondScanCompleted.await(5, TimeUnit.SECONDS))
        assertEquals(2, scanCount.get())
    }

    @Test
    fun `api manager sends X-API-Key only when HsApi key is non-empty and never when unconfigured`() {
        val server = MockWebServer().apply { start() }
        try {
            val host = server.url("/").toString().trimEnd('/')
            val hsManager = ApiManager(host, HsApi.headers)
            val plainManager = ApiManager(host)
            repeat(5) { server.enqueue(MockResponse().setBody("{}")) }

            // Default null key omits header
            hsManager.doOkHttpGet("hashes")
            assertNull(server.takeRequest().getHeader("X-API-Key"))

            // Empty string key also omits header
            HsApi.apiKey = ""
            hsManager.doOkHttpGet("hashes")
            assertNull(server.takeRequest().getHeader("X-API-Key"))

            // Setting key later applies to both doOkHttpGet and get()
            HsApi.apiKey = "live-key"
            hsManager.doOkHttpGet("hashes")
            assertEquals("live-key", server.takeRequest().getHeader("X-API-Key"))

            hsManager.get("hashes")?.close()
            assertEquals("live-key", server.takeRequest().getHeader("X-API-Key"))

            // Unconfigured ApiManager (e.g. broadcast host) never sends the key
            plainManager.doOkHttpGet("hashes")
            assertNull(server.takeRequest().getHeader("X-API-Key"))
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun `cancelled request does not retry when transport wraps InterruptedIOException`() {
        val entered = CountDownLatch(1)
        val attempts = AtomicInteger(0)
        // Large backoff makes any unwanted retry immediately obvious via timeout
        val slowRetryApi = BlockchairApi(
            chainId = "bitcoin",
            transport = object : BlockchairTransport {
                override fun get(resource: String): JsonValue {
                    attempts.incrementAndGet()
                    entered.countDown()
                    try {
                        Thread.sleep(10_000)
                    } catch (e: InterruptedException) {
                        // Mirror ApiManager.doOkHttpGet wrapping InterruptedIOException as Other
                        // while leaving the worker thread's interrupt status set.
                        Thread.currentThread().interrupt()
                        throw ApiManagerException.Other("InterruptedIOException: cancelled")
                    }
                    return JsonObject().add(
                        "data",
                        JsonObject()
                            .add("addresses", JsonObject())
                            .add("transactions", JsonArray())
                    )
                }

                override fun post(resource: String, body: String): JsonValue = Json.NULL
            },
            requestSpacingMs = 5L,
            retryBaseDelayMs = 5_000L,
            maxAttempts = 4,
        )

        val thrown = AtomicReference<Throwable?>()
        val callerDone = CountDownLatch(1)
        val caller = Thread {
            try {
                slowRetryApi.transactions(listOf("bc1qcancel"), null)
            } catch (t: Throwable) {
                thrown.set(t)
            } finally {
                callerDone.countDown()
            }
        }
        caller.start()
        assertTrue(entered.await(5, TimeUnit.SECONDS))

        caller.interrupt()
        assertTrue(callerDone.await(2, TimeUnit.SECONDS))
        assertTrue("Expected InterruptedException, got ${thrown.get()}", thrown.get() is InterruptedException)

        // Follow-up request on the shared executor must complete immediately without spurious
        // interruption and proves the cancelled task did not queue retries on the shared thread.
        val healthyApi = fastApi("dogecoin", object : BlockchairTransport {
            override fun get(resource: String): JsonValue = JsonObject().add(
                "data",
                JsonObject()
                    .add("addresses", JsonObject())
                    .add("transactions", JsonArray())
            )

            override fun post(resource: String, body: String): JsonValue = Json.NULL
        })
        assertEquals(emptyList<TransactionItem>(), healthyApi.transactions(listOf("D1"), null))
        assertEquals(1, attempts.get())
    }

    @Test
    fun `terminate interrupts blocking scan suppresses stale callbacks and allows clean restart`() {
        val storage = mock(IStorage::class.java)
        val restoreKeyConverter = mock(IRestoreKeyConverter::class.java)
        val lastBlockProvider = mock(BlockchairLastBlockProvider::class.java)
        val publicKeyManager = mock(IPublicKeyManager::class.java)
        val blockchain = mock(Blockchain::class.java)
        val apiSyncStateManager = mock(ApiSyncStateManager::class.java)

        val key = PublicKey().apply { path = "0/0/0" }
        `when`(storage.getPublicKeys()).thenReturn(listOf(key))
        `when`(restoreKeyConverter.keysForApiRestore(key)).thenReturn(listOf("addr1"))
        `when`(apiSyncStateManager.restored).thenReturn(false)
        `when`(lastBlockProvider.lastBlockHeader()).thenReturn(BlockHeaderItem(ByteArray(32), 100, 1_700_000_000L))

        val firstEntered = CountDownLatch(1)
        val attempts = AtomicInteger(0)
        val activeScans = AtomicInteger(0)
        val maxConcurrentScans = AtomicInteger(0)

        val blockchairApi = BlockchairApi(
            chainId = "bitcoin",
            transport = object : BlockchairTransport {
                override fun get(resource: String): JsonValue {
                    val call = attempts.incrementAndGet()
                    if (call == 1) {
                        firstEntered.countDown()
                        try {
                            Thread.sleep(10_000)
                        } catch (_: InterruptedException) {
                            Thread.currentThread().interrupt()
                            throw ApiManagerException.Other("InterruptedIOException: terminated")
                        }
                    }
                    return JsonObject().add(
                        "data",
                        JsonObject()
                            .add("addresses", JsonObject())
                            .add("transactions", JsonArray())
                    )
                }

                override fun post(resource: String, body: String): JsonValue = Json.NULL
            },
            requestSpacingMs = 5L,
            retryBaseDelayMs = 5_000L,
            maxAttempts = 4,
        )

        val provider = object : IApiTransactionProvider {
            override fun transactions(addresses: List<String>, stopHeight: Int?): List<TransactionItem> {
                val active = activeScans.incrementAndGet()
                maxConcurrentScans.accumulateAndGet(active, Math::max)
                try {
                    return blockchairApi.transactions(addresses, stopHeight)
                } finally {
                    activeScans.decrementAndGet()
                }
            }
        }

        val successCount = AtomicInteger(0)
        val failureCount = AtomicInteger(0)
        val restartCompleted = CountDownLatch(1)

        val syncer = BlockchairApiSyncer(
            storage = storage,
            restoreKeyConverter = restoreKeyConverter,
            transactionProvider = provider,
            lastBlockProvider = lastBlockProvider,
            publicKeyManager = publicKeyManager,
            blockchain = blockchain,
            apiSyncStateManager = apiSyncStateManager,
        )
        syncer.listener = object : IApiSyncerListener {
            override fun onSyncSuccess() {
                successCount.incrementAndGet()
                restartCompleted.countDown()
            }

            override fun onSyncFailed(error: Throwable) {
                failureCount.incrementAndGet()
            }

            override fun onTransactionsFound(count: Int) = Unit
        }

        syncer.sync()
        assertTrue(firstEntered.await(5, TimeUnit.SECONDS))

        // Terminate must interrupt the blocking scan, skip retries, and fire no callbacks
        syncer.terminate()
        // Immediately restart; prior scan must drain before the restarted scan enters
        syncer.sync()

        assertTrue(restartCompleted.await(5, TimeUnit.SECONDS))
        assertEquals(1, maxConcurrentScans.get())
        assertEquals(2, attempts.get())
        assertEquals(1, successCount.get())
        assertEquals(0, failureCount.get())
        verify(apiSyncStateManager).restored = true
    }

    @Test
    fun `terminate suppresses restored flag and callbacks even if provider returns normally`() {
        val storage = mock(IStorage::class.java)
        val restoreKeyConverter = mock(IRestoreKeyConverter::class.java)
        val lastBlockProvider = mock(BlockchairLastBlockProvider::class.java)
        val publicKeyManager = mock(IPublicKeyManager::class.java)
        val blockchain = mock(Blockchain::class.java)
        val apiSyncStateManager = mock(ApiSyncStateManager::class.java)

        val key = PublicKey().apply { path = "0/0/0" }
        `when`(storage.getPublicKeys()).thenReturn(listOf(key))
        `when`(restoreKeyConverter.keysForApiRestore(key)).thenReturn(listOf("addr1"))
        `when`(apiSyncStateManager.restored).thenReturn(false)

        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val exited = CountDownLatch(1)

        val provider = object : IApiTransactionProvider {
            override fun transactions(addresses: List<String>, stopHeight: Int?): List<TransactionItem> {
                entered.countDown()
                // Ignore interrupt to simulate returning right after terminate() raced
                while (true) {
                    try {
                        if (release.await(5, TimeUnit.SECONDS)) break
                    } catch (_: InterruptedException) {
                        // intentionally swallow to test post-return active check
                    }
                }
                exited.countDown()
                return emptyList()
            }
        }

        val callbackFired = AtomicInteger(0)
        val syncer = BlockchairApiSyncer(
            storage = storage,
            restoreKeyConverter = restoreKeyConverter,
            transactionProvider = provider,
            lastBlockProvider = lastBlockProvider,
            publicKeyManager = publicKeyManager,
            blockchain = blockchain,
            apiSyncStateManager = apiSyncStateManager,
        )
        syncer.listener = object : IApiSyncerListener {
            override fun onSyncSuccess() {
                callbackFired.incrementAndGet()
            }

            override fun onSyncFailed(error: Throwable) {
                callbackFired.incrementAndGet()
            }

            override fun onTransactionsFound(count: Int) {
                callbackFired.incrementAndGet()
            }
        }

        syncer.sync()
        assertTrue(entered.await(5, TimeUnit.SECONDS))

        syncer.terminate()
        release.countDown()
        assertTrue(exited.await(5, TimeUnit.SECONDS))
        // Allow coroutine unwind to settle
        Thread.sleep(100)

        assertEquals(0, callbackFired.get())
        assertFalse(apiSyncStateManager.restored)
        verify(apiSyncStateManager, never()).restored = true
        verify(lastBlockProvider, never()).lastBlockHeader()
    }
}
