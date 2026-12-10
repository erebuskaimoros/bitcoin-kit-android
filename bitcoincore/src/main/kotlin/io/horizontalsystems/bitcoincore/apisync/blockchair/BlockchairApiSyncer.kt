package io.horizontalsystems.bitcoincore.apisync.blockchair

import io.horizontalsystems.bitcoincore.blocks.Blockchain
import io.horizontalsystems.bitcoincore.core.IApiSyncer
import io.horizontalsystems.bitcoincore.core.IApiSyncerListener
import io.horizontalsystems.bitcoincore.core.IApiTransactionProvider
import io.horizontalsystems.bitcoincore.core.IPublicKeyManager
import io.horizontalsystems.bitcoincore.core.IStorage
import io.horizontalsystems.bitcoincore.extensions.toReversedByteArray
import io.horizontalsystems.bitcoincore.managers.ApiSyncStateManager
import io.horizontalsystems.bitcoincore.managers.IRestoreKeyConverter
import io.horizontalsystems.bitcoincore.models.BlockHash
import io.horizontalsystems.bitcoincore.models.BlockHashPublicKey
import io.horizontalsystems.bitcoincore.models.PublicKey
import io.horizontalsystems.bitcoincore.storage.BlockHeader
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import java.util.logging.Logger

class BlockchairApiSyncer(
    private val storage: IStorage,
    private val restoreKeyConverter: IRestoreKeyConverter,
    private val transactionProvider: IApiTransactionProvider,
    private val lastBlockProvider: BlockchairLastBlockProvider,
    private val publicKeyManager: IPublicKeyManager,
    private val blockchain: Blockchain,
    private val apiSyncStateManager: ApiSyncStateManager,
) : IApiSyncer {

    private val logger = Logger.getLogger("BlockchairApiSyncer")
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    // A retry can arrive while a previous scan is still running (connection flaps,
    // manual refresh); two interleaved scans write discovery state concurrently and
    // finish in arbitrary order, so only one scan may run at a time.
    private val syncLock = Any()
    private var syncJob: Job? = null
    private val drainingJobs = mutableListOf<Job>()

    override var listener: IApiSyncerListener? = null

    override val willSync: Boolean = true

    override fun sync() {
        synchronized(syncLock) {
            if (syncJob?.isActive == true) return
            drainingJobs.removeAll { !it.isActive }
            val priorJobs = drainingJobs.toList()
            lateinit var launched: Job
            launched = scope.launch(start = CoroutineStart.LAZY) {
                try {
                    for (prior in priorJobs) {
                        prior.join()
                    }
                    ensureActive()
                    runInterruptible {
                        scan(launched)
                    }
                    val stillOwned = synchronized(syncLock) {
                        if (syncJob === launched) {
                            apiSyncStateManager.restored = true
                            syncJob = null
                            true
                        } else {
                            false
                        }
                    }
                    if (stillOwned) {
                        listener?.onSyncSuccess()
                    }
                } catch (e: CancellationException) {
                    clearSyncJob(launched)
                    throw e
                } catch (e: Throwable) {
                    if (clearSyncJob(launched)) {
                        handleError(e)
                    }
                }
            }
            syncJob = launched
            launched.start()
        }
    }

    private fun isCurrentJob(job: Job): Boolean = synchronized(syncLock) {
        syncJob === job
    }

    private fun clearSyncJob(job: Job): Boolean = synchronized(syncLock) {
        if (syncJob === job) {
            syncJob = null
            true
        } else {
            false
        }
    }

    private fun checkActive(job: Job) {
        if (Thread.currentThread().isInterrupted || !isCurrentJob(job)) {
            throw CancellationException("BlockchairApiSyncer terminated")
        }
    }

    override fun terminate() {
        synchronized(syncLock) {
            drainingJobs.removeAll { !it.isActive }
            syncJob?.let { current ->
                if (current.isActive) {
                    drainingJobs.add(current)
                }
                current.cancel()
            }
            syncJob = null
            scope.coroutineContext.cancelChildren()
        }
    }

    private fun handleError(error: Throwable) {
        logger.severe("Error: ${error.message}")
        listener?.onSyncFailed(error)
    }

    private fun fetchLastBlock(job: Job) {
        checkActive(job)
        val blockHeaderItem = lastBlockProvider.lastBlockHeader()
        checkActive(job)
        val header = BlockHeader(
            version = 0,
            hash = blockHeaderItem.hash,
            previousBlockHeaderHash = byteArrayOf(),
            merkleRoot = byteArrayOf(),
            timestamp = blockHeaderItem.timestamp,
            bits = 0,
            nonce = 0
        )

        blockchain.insertLastBlock(header, blockHeaderItem.height)
    }

    private fun scan(job: Job) {
        checkActive(job)
        val allKeys = storage.getPublicKeys()
        // A height-based cutoff is only valid for incremental re-scans of a wallet
        // whose initial restore has completed. During the initial restore the storage
        // may already hold block hashes from an earlier failed attempt; using their
        // height as a cutoff would skip all older history for keys discovered later
        // (gap expansion), permanently losing transactions.
        val stopHeight = if (apiSyncStateManager.restored) {
            storage.downloadedTransactionsBestBlockHeight()
        } else {
            null
        }
        fetchRecursive(allKeys, allKeys, stopHeight, job)
        fetchLastBlock(job)
        checkActive(job)
    }

    private fun fetchRecursive(
        keys: List<PublicKey>,
        allKeys: List<PublicKey>,
        stopHeight: Int?,
        job: Job,
    ) {
        checkActive(job)
        val publicKeyMap = mutableMapOf<String, PublicKey>()
        val addresses = mutableListOf<String>()

        for (key in keys) {
            val restoreKeys = restoreKeyConverter.keysForApiRestore(key)
            for (address in restoreKeys) {
                addresses.add(address)
                publicKeyMap[address] = key
            }
        }

        val transactionItems = transactionProvider.transactions(addresses, stopHeight)
        checkActive(job)
        val blockHashes = mutableListOf<BlockHash>()
        val blockHashPublicKeys = mutableListOf<BlockHashPublicKey>()

        for (transactionItem in transactionItems) {
            val hash = transactionItem.blockHash.toReversedByteArray()

            if (blockHashes.none { it.headerHash.contentEquals(hash) }) {
                BlockHash(hash, transactionItem.blockHeight).also {
                    blockHashes.add(it)
                }
            }

            transactionItem.addressItems.forEach { addressItem ->
                val publicKey = publicKeyMap[addressItem.address] ?: publicKeyMap[addressItem.script]
                if (publicKey != null) {
                    blockHashPublicKeys.add(BlockHashPublicKey(hash, publicKey.path))
                }
            }
        }

        storage.addBlockHashes(blockHashes)
        storage.addBockHashPublicKeys(blockHashPublicKeys)
        listener?.onTransactionsFound(transactionItems.size)

        publicKeyManager.fillGap()
        checkActive(job)

        val _allKeys = storage.getPublicKeys()
        val newKeys = _allKeys.minus(allKeys.toSet())

        if (newKeys.isNotEmpty()) {
            fetchRecursive(newKeys, _allKeys, stopHeight, job)
        }
    }
}
