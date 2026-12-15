package com.example.ui.viewmodel

import android.app.Application
import android.content.Context
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.data.local.AppDatabase
import com.example.data.model.HoldSummary
import com.example.data.model.Product
import com.example.data.model.PureWeightCalculator
import com.example.data.model.Shop
import com.example.data.model.Transaction
import com.example.data.remote.FirebaseSyncManager
import com.example.data.remote.SyncStatus
import com.example.data.repository.SilverRepository
import com.example.ui.localization.AppLanguage
import com.example.ui.theme.AppThemeMode
import com.example.util.ImageUtils
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

class SilverViewModel(application: Application) : AndroidViewModel(application) {

    private val prefs = application.getSharedPreferences("silver_erp_prefs", Context.MODE_PRIVATE)
    private val _language = MutableStateFlow(
        AppLanguage.fromCode(prefs.getString("app_language", AppLanguage.ENGLISH.code))
    )
    val language: StateFlow<AppLanguage> = _language.asStateFlow()

    fun setLanguage(lang: AppLanguage) {
        _language.value = lang
        prefs.edit().putString("app_language", lang.code).apply()
    }

    fun toggleLanguage() {
        val next = if (_language.value == AppLanguage.TAMIL) AppLanguage.ENGLISH else AppLanguage.TAMIL
        setLanguage(next)
    }

    private val _themeMode = MutableStateFlow(
        AppThemeMode.fromCode(prefs.getString("theme_mode", AppThemeMode.SYSTEM.code))
    )
    val themeMode: StateFlow<AppThemeMode> = _themeMode.asStateFlow()

    fun setThemeMode(mode: AppThemeMode) {
        _themeMode.value = mode
        prefs.edit().putString("theme_mode", mode.code).apply()
    }

    fun toggleDarkMode(currentlyDark: Boolean) {
        setThemeMode(if (currentlyDark) AppThemeMode.LIGHT else AppThemeMode.DARK)
    }

    private val db = AppDatabase.getDatabase(application)
    private val repository = SilverRepository(db.shopDao(), db.productDao(), db.transactionDao())
    val firebaseSyncManager = FirebaseSyncManager()

    val syncStatus: StateFlow<SyncStatus> = firebaseSyncManager.syncStatus

    private val _isRefreshing = MutableStateFlow(false)
    val isRefreshing: StateFlow<Boolean> = _isRefreshing.asStateFlow()

    private val syncMutex = Mutex()
    private val prefsLock = Any()
    private var lastGeneratedId = 0L

    companion object {
        private const val KEY_PENDING_SHOP_UPSERTS = "pending_shop_upserts"
        private const val KEY_PENDING_PRODUCT_UPSERTS = "pending_product_upserts"
        private const val KEY_PENDING_TX_UPSERTS = "pending_tx_upserts"
        private const val KEY_PENDING_SHOP_DELETES = "pending_shop_deletes"
        private const val KEY_PENDING_PRODUCT_DELETES = "pending_product_deletes"
        private const val KEY_PENDING_TX_DELETES = "pending_tx_deletes"
        private const val KEY_KNOWN_CLOUD_SHOPS = "known_cloud_shop_ids"
        private const val KEY_KNOWN_CLOUD_PRODUCTS = "known_cloud_product_ids"
        private const val KEY_KNOWN_CLOUD_TXS = "known_cloud_tx_ids"
    }

    @Synchronized
    private fun nextUniqueId(): Long {
        val now = System.currentTimeMillis()
        lastGeneratedId = maxOf(now, lastGeneratedId + 1L)
        return lastGeneratedId
    }

    private fun getIdSet(key: String): Set<Long> = synchronized(prefsLock) {
        prefs.getStringSet(key, emptySet())
            ?.mapNotNull { it.toLongOrNull() }
            ?.toSet()
            ?: emptySet()
    }

    private fun addToIdSet(key: String, ids: Collection<Long>) {
        if (ids.isEmpty()) return
        synchronized(prefsLock) {
            val current = prefs.getStringSet(key, emptySet())?.toMutableSet() ?: mutableSetOf()
            ids.forEach { current.add(it.toString()) }
            prefs.edit().putStringSet(key, current).apply()
        }
    }

    private fun removeFromIdSet(key: String, ids: Collection<Long>) {
        if (ids.isEmpty()) return
        synchronized(prefsLock) {
            val current = prefs.getStringSet(key, emptySet())?.toMutableSet() ?: mutableSetOf()
            var changed = false
            ids.forEach { if (current.remove(it.toString())) changed = true }
            if (changed) {
                prefs.edit().putStringSet(key, current).apply()
            }
        }
    }

    private fun markPendingUpsert(upsertKey: String, deleteKey: String, id: Long) {
        addToIdSet(upsertKey, listOf(id))
        removeFromIdSet(deleteKey, listOf(id))
    }

    private fun markUpsertSynced(upsertKey: String, knownKey: String, id: Long) {
        removeFromIdSet(upsertKey, listOf(id))
        addToIdSet(knownKey, listOf(id))
    }

    private fun markPendingDelete(upsertKey: String, deleteKey: String, id: Long) {
        removeFromIdSet(upsertKey, listOf(id))
        addToIdSet(deleteKey, listOf(id))
    }

    private fun markDeleteSynced(deleteKey: String, knownKey: String, id: Long) {
        removeFromIdSet(deleteKey, listOf(id))
        removeFromIdSet(knownKey, listOf(id))
    }

    init {
        // Start real-time Firebase Firestore synchronization listener + periodic IPv4 REST fallback
        firebaseSyncManager.startRealtimeSync(
            onShopsReceived = { remoteShops ->
                viewModelScope.launch {
                    val pendingDeletes = getIdSet(KEY_PENDING_SHOP_DELETES)
                    val pendingUpserts = getIdSet(KEY_PENDING_SHOP_UPSERTS)
                    val filtered = remoteShops.filter { it.id !in pendingDeletes }
                    if (filtered.isNotEmpty()) {
                        repository.saveShopsFromRemote(filtered, skipIds = pendingUpserts)
                        addToIdSet(KEY_KNOWN_CLOUD_SHOPS, filtered.map { it.id })
                    }
                }
            },
            onProductsReceived = { remoteProducts ->
                viewModelScope.launch {
                    val pendingDeletes = getIdSet(KEY_PENDING_PRODUCT_DELETES)
                    val pendingUpserts = getIdSet(KEY_PENDING_PRODUCT_UPSERTS)
                    val filtered = remoteProducts.filter { it.id !in pendingDeletes }
                    if (filtered.isNotEmpty()) {
                        repository.saveProductsFromRemote(filtered, skipIds = pendingUpserts)
                        addToIdSet(KEY_KNOWN_CLOUD_PRODUCTS, filtered.map { it.id })
                    }
                }
            },
            onTransactionsReceived = { remoteTxs ->
                viewModelScope.launch {
                    val pendingDeletes = getIdSet(KEY_PENDING_TX_DELETES)
                    val pendingUpserts = getIdSet(KEY_PENDING_TX_UPSERTS)
                    val filtered = remoteTxs.filter { it.id !in pendingDeletes }
                    if (filtered.isNotEmpty()) {
                        repository.saveTransactionsFromRemote(filtered, skipIds = pendingUpserts)
                        addToIdSet(KEY_KNOWN_CLOUD_TXS, filtered.map { it.id })
                    }
                }
            },
            onShopsRemoved = { removedIds ->
                viewModelScope.launch {
                    val pendingUpserts = getIdSet(KEY_PENDING_SHOP_UPSERTS)
                    removedIds.filter { it !in pendingUpserts }.forEach {
                        repository.deleteShopById(it)
                        removeFromIdSet(KEY_KNOWN_CLOUD_SHOPS, listOf(it))
                    }
                }
            },
            onProductsRemoved = { removedIds ->
                viewModelScope.launch {
                    val pendingUpserts = getIdSet(KEY_PENDING_PRODUCT_UPSERTS)
                    removedIds.filter { it !in pendingUpserts }.forEach {
                        repository.deleteProductById(it)
                        removeFromIdSet(KEY_KNOWN_CLOUD_PRODUCTS, listOf(it))
                    }
                }
            },
            onTransactionsRemoved = { removedIds ->
                viewModelScope.launch {
                    val pendingUpserts = getIdSet(KEY_PENDING_TX_UPSERTS)
                    removedIds.filter { it !in pendingUpserts }.forEach {
                        repository.deleteTransactionById(it)
                        removeFromIdSet(KEY_KNOWN_CLOUD_TXS, listOf(it))
                    }
                }
            },
            onRestPollCycle = {
                performTwoWayRestSync(updateStatus = false)
            }
        )
    }

    override fun onCleared() {
        super.onCleared()
        firebaseSyncManager.stopRealtimeSync()
    }

    private suspend fun flushPendingQueues() {
        // 1. Flush pending deletes
        getIdSet(KEY_PENDING_SHOP_DELETES).forEach { id ->
            if (firebaseSyncManager.deleteShop(id)) {
                markDeleteSynced(KEY_PENDING_SHOP_DELETES, KEY_KNOWN_CLOUD_SHOPS, id)
            }
        }
        getIdSet(KEY_PENDING_PRODUCT_DELETES).forEach { id ->
            if (firebaseSyncManager.deleteProduct(id)) {
                markDeleteSynced(KEY_PENDING_PRODUCT_DELETES, KEY_KNOWN_CLOUD_PRODUCTS, id)
            }
        }
        getIdSet(KEY_PENDING_TX_DELETES).forEach { id ->
            if (firebaseSyncManager.deleteTransaction(id)) {
                markDeleteSynced(KEY_PENDING_TX_DELETES, KEY_KNOWN_CLOUD_TXS, id)
            }
        }

        // 2. Flush pending upserts
        val localShops = repository.allShops.first().associateBy { it.id }
        getIdSet(KEY_PENDING_SHOP_UPSERTS).forEach { id ->
            val shop = localShops[id]
            if (shop == null) {
                removeFromIdSet(KEY_PENDING_SHOP_UPSERTS, listOf(id))
            } else if (firebaseSyncManager.syncShop(shop)) {
                markUpsertSynced(KEY_PENDING_SHOP_UPSERTS, KEY_KNOWN_CLOUD_SHOPS, id)
            }
        }

        val localProducts = repository.allProducts.first().associateBy { it.id }
        getIdSet(KEY_PENDING_PRODUCT_UPSERTS).forEach { id ->
            val product = localProducts[id]
            if (product == null) {
                removeFromIdSet(KEY_PENDING_PRODUCT_UPSERTS, listOf(id))
            } else {
                val uploadedUri = uploadTransactionImages(product.imageUri)
                val readyProduct = if (uploadedUri != product.imageUri) {
                    product.copy(imageUri = uploadedUri).also { repository.updateProduct(it) }
                } else product
                if (firebaseSyncManager.syncProduct(readyProduct)) {
                    markUpsertSynced(KEY_PENDING_PRODUCT_UPSERTS, KEY_KNOWN_CLOUD_PRODUCTS, id)
                }
            }
        }

        val localTxs = repository.allTransactions.first().associateBy { it.id }
        getIdSet(KEY_PENDING_TX_UPSERTS).forEach { id ->
            val tx = localTxs[id]
            if (tx == null) {
                removeFromIdSet(KEY_PENDING_TX_UPSERTS, listOf(id))
            } else {
                val uploadedUri = uploadTransactionImages(tx.imageUri)
                val readyTx = if (uploadedUri != tx.imageUri) {
                    tx.copy(imageUri = uploadedUri).also { repository.updateTransaction(it) }
                } else tx
                if (firebaseSyncManager.syncTransaction(readyTx)) {
                    markUpsertSynced(KEY_PENDING_TX_UPSERTS, KEY_KNOWN_CLOUD_TXS, id)
                }
            }
        }
    }

    private suspend fun performTwoWayRestSync(updateStatus: Boolean) = syncMutex.withLock {
        flushPendingQueues()

        val remote = firebaseSyncManager.pullAllFromRest(updateStatus = updateStatus) ?: return@withLock

        val pendingShopDeletes = getIdSet(KEY_PENDING_SHOP_DELETES)
        val pendingProductDeletes = getIdSet(KEY_PENDING_PRODUCT_DELETES)
        val pendingTxDeletes = getIdSet(KEY_PENDING_TX_DELETES)

        val remoteShops = remote.shops.filter { it.id !in pendingShopDeletes }
        val remoteProducts = remote.products.filter { it.id !in pendingProductDeletes }
        val remoteTxs = remote.transactions.filter { it.id !in pendingTxDeletes }

        val remoteShopIds = remote.shops.map { it.id }.toSet()
        val remoteProductIds = remote.products.map { it.id }.toSet()
        val remoteTxIds = remote.transactions.map { it.id }.toSet()

        val remoteShopNames = remote.shops.map { it.shopName.trim().lowercase() }.toSet()
        val remoteProductNames = remote.products.map { it.productName.trim().lowercase() }.toSet()

        // Push any local-only records that have never been synced to cloud yet
        val knownCloudShops = getIdSet(KEY_KNOWN_CLOUD_SHOPS)
        repository.allShops.first().forEach { local ->
            if (local.id !in remoteShopIds &&
                local.id !in knownCloudShops &&
                local.id !in pendingShopDeletes &&
                local.shopName.trim().lowercase() !in remoteShopNames
            ) {
                if (firebaseSyncManager.syncShop(local)) {
                    addToIdSet(KEY_KNOWN_CLOUD_SHOPS, listOf(local.id))
                }
            }
        }

        val knownCloudProducts = getIdSet(KEY_KNOWN_CLOUD_PRODUCTS)
        repository.allProducts.first().forEach { local ->
            if (local.id !in remoteProductIds &&
                local.id !in knownCloudProducts &&
                local.id !in pendingProductDeletes &&
                local.productName.trim().lowercase() !in remoteProductNames
            ) {
                val uploadedUri = uploadTransactionImages(local.imageUri)
                val readyProduct = if (uploadedUri != local.imageUri) {
                    local.copy(imageUri = uploadedUri).also { repository.updateProduct(it) }
                } else local
                if (firebaseSyncManager.syncProduct(readyProduct)) {
                    addToIdSet(KEY_KNOWN_CLOUD_PRODUCTS, listOf(local.id))
                }
            }
        }

        val knownCloudTxs = getIdSet(KEY_KNOWN_CLOUD_TXS)
        repository.allTransactions.first().forEach { local ->
            if (local.id !in remoteTxIds &&
                local.id !in knownCloudTxs &&
                local.id !in pendingTxDeletes
            ) {
                val matchedRemote = remote.transactions.any { r ->
                    r.date == local.date &&
                        r.shopName.equals(local.shopName, ignoreCase = true) &&
                        r.type == local.type &&
                        r.weight == local.weight &&
                        r.pureWeight == local.pureWeight
                }
                if (!matchedRemote) {
                    val uploadedUri = uploadTransactionImages(local.imageUri)
                    val readyTx = if (uploadedUri != local.imageUri) {
                        local.copy(imageUri = uploadedUri).also { repository.updateTransaction(it) }
                    } else local
                    if (firebaseSyncManager.syncTransaction(readyTx)) {
                        addToIdSet(KEY_KNOWN_CLOUD_TXS, listOf(local.id))
                    }
                }
            }
        }

        // Reconcile items deleted remotely on another device
        val pendingShopUpserts = getIdSet(KEY_PENDING_SHOP_UPSERTS)
        getIdSet(KEY_KNOWN_CLOUD_SHOPS).forEach { knownId ->
            if (knownId !in remoteShopIds && knownId !in pendingShopUpserts) {
                repository.deleteShopById(knownId)
                removeFromIdSet(KEY_KNOWN_CLOUD_SHOPS, listOf(knownId))
            }
        }

        val pendingProductUpserts = getIdSet(KEY_PENDING_PRODUCT_UPSERTS)
        getIdSet(KEY_KNOWN_CLOUD_PRODUCTS).forEach { knownId ->
            if (knownId !in remoteProductIds && knownId !in pendingProductUpserts) {
                repository.deleteProductById(knownId)
                removeFromIdSet(KEY_KNOWN_CLOUD_PRODUCTS, listOf(knownId))
            }
        }

        val pendingTxUpserts = getIdSet(KEY_PENDING_TX_UPSERTS)
        getIdSet(KEY_KNOWN_CLOUD_TXS).forEach { knownId ->
            if (knownId !in remoteTxIds && knownId !in pendingTxUpserts) {
                repository.deleteTransactionById(knownId)
                removeFromIdSet(KEY_KNOWN_CLOUD_TXS, listOf(knownId))
            }
        }

        // Merge incoming remote data into Room
        if (remoteShops.isNotEmpty()) {
            repository.saveShopsFromRemote(remoteShops, skipIds = pendingShopUpserts)
            addToIdSet(KEY_KNOWN_CLOUD_SHOPS, remoteShops.map { it.id })
        }
        if (remoteProducts.isNotEmpty()) {
            repository.saveProductsFromRemote(remoteProducts, skipIds = pendingProductUpserts)
            addToIdSet(KEY_KNOWN_CLOUD_PRODUCTS, remoteProducts.map { it.id })
        }
        if (remoteTxs.isNotEmpty()) {
            repository.saveTransactionsFromRemote(remoteTxs, skipIds = pendingTxUpserts)
            addToIdSet(KEY_KNOWN_CLOUD_TXS, remoteTxs.map { it.id })
        }
    }

    fun refreshFromCloud() {
        if (_isRefreshing.value) return
        viewModelScope.launch {
            _isRefreshing.value = true
            try {
                performTwoWayRestSync(updateStatus = true)
            } finally {
                _isRefreshing.value = false
            }
        }
    }

    fun syncToFirebase() {
        viewModelScope.launch {
            syncMutex.withLock {
                val currentShops = repository.allShops.first()
                val currentProducts = repository.allProducts.first()
                val currentTxs = repository.allTransactions.first()
                if (currentShops.isNotEmpty() || currentProducts.isNotEmpty() || currentTxs.isNotEmpty()) {
                    val allOk = firebaseSyncManager.syncAllData(currentShops, currentProducts, currentTxs)
                    if (allOk) {
                        removeFromIdSet(KEY_PENDING_SHOP_UPSERTS, currentShops.map { it.id })
                        removeFromIdSet(KEY_PENDING_PRODUCT_UPSERTS, currentProducts.map { it.id })
                        removeFromIdSet(KEY_PENDING_TX_UPSERTS, currentTxs.map { it.id })
                        addToIdSet(KEY_KNOWN_CLOUD_SHOPS, currentShops.map { it.id })
                        addToIdSet(KEY_KNOWN_CLOUD_PRODUCTS, currentProducts.map { it.id })
                        addToIdSet(KEY_KNOWN_CLOUD_TXS, currentTxs.map { it.id })
                    }
                }
            }
            performTwoWayRestSync(updateStatus = true)
        }
    }

    val shops: StateFlow<List<Shop>> = repository.allShops
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val products: StateFlow<List<Product>> = repository.allProducts
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val transactions: StateFlow<List<Transaction>> = repository.allTransactions
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val holdSummary: StateFlow<HoldSummary> = repository.holdSummary
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), HoldSummary())

    // Search and Filters for Transactions
    val searchQuery = MutableStateFlow("")
    val selectedShopFilterId = MutableStateFlow<Long?>(null)
    val selectedTypeFilter = MutableStateFlow<String?>(null)

    val filteredTransactions: StateFlow<List<Transaction>> = combine(
        transactions,
        searchQuery,
        selectedShopFilterId,
        selectedTypeFilter
    ) { txs, query, shopId, type ->
        txs.filter { tx ->
            val matchesQuery = query.isBlank() ||
                    tx.shopName.contains(query, ignoreCase = true) ||
                    tx.remarks.contains(query, ignoreCase = true) ||
                    tx.type.contains(query, ignoreCase = true)
            val matchesShop = shopId == null || tx.shopId == shopId
            val matchesType = type.isNullOrBlank() || tx.type.equals(type, ignoreCase = true)
            matchesQuery && matchesShop && matchesType
        }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    private suspend fun uploadTransactionImages(rawImageUri: String): String {
        if (rawImageUri.isBlank()) return ""
        val uris = ImageUtils.parseImageUris(rawImageUri)
        val uploadedList = uris.map { uriStr ->
            if (uriStr.startsWith("content://") || uriStr.startsWith("file://")) {
                firebaseSyncManager.uploadImageToStorage(getApplication(), uriStr)
            } else {
                uriStr
            }
        }
        return ImageUtils.joinImageUris(uploadedList)
    }

    // Shop Operations
    fun addShop(shopName: String, ownerName: String, phone: String, address: String, gstNumber: String, notes: String) {
        viewModelScope.launch {
            val shopId = nextUniqueId()
            val shop = Shop(
                id = shopId,
                shopName = shopName.trim(),
                ownerName = ownerName.trim(),
                phone = phone.trim(),
                address = address.trim(),
                gstNumber = gstNumber.trim(),
                notes = notes.trim()
            )
            val newId = repository.insertShop(shop)
            val insertedShop = shop.copy(id = newId)
            markPendingUpsert(KEY_PENDING_SHOP_UPSERTS, KEY_PENDING_SHOP_DELETES, newId)
            if (firebaseSyncManager.syncShop(insertedShop)) {
                markUpsertSynced(KEY_PENDING_SHOP_UPSERTS, KEY_KNOWN_CLOUD_SHOPS, newId)
            }
        }
    }

    fun updateShop(shop: Shop) {
        viewModelScope.launch {
            repository.updateShop(shop)
            markPendingUpsert(KEY_PENDING_SHOP_UPSERTS, KEY_PENDING_SHOP_DELETES, shop.id)
            if (firebaseSyncManager.syncShop(shop)) {
                markUpsertSynced(KEY_PENDING_SHOP_UPSERTS, KEY_KNOWN_CLOUD_SHOPS, shop.id)
            }
            val currentTxs = transactions.value
            currentTxs.filter { it.shopId == shop.id }.forEach { tx ->
                if (tx.shopName != shop.shopName) {
                    val updatedTx = tx.copy(shopName = shop.shopName)
                    repository.updateTransaction(updatedTx)
                    markPendingUpsert(KEY_PENDING_TX_UPSERTS, KEY_PENDING_TX_DELETES, updatedTx.id)
                    if (firebaseSyncManager.syncTransaction(updatedTx)) {
                        markUpsertSynced(KEY_PENDING_TX_UPSERTS, KEY_KNOWN_CLOUD_TXS, updatedTx.id)
                    }
                }
            }
        }
    }

    fun deleteShop(shop: Shop) {
        viewModelScope.launch {
            repository.deleteShop(shop)
            markPendingDelete(KEY_PENDING_SHOP_UPSERTS, KEY_PENDING_SHOP_DELETES, shop.id)
            if (firebaseSyncManager.deleteShop(shop.id)) {
                markDeleteSynced(KEY_PENDING_SHOP_DELETES, KEY_KNOWN_CLOUD_SHOPS, shop.id)
            }
        }
    }

    // Product Operations
    fun addProduct(productName: String, category: String, defaultWeight: Double, imageUri: String = "") {
        viewModelScope.launch {
            val names = productName.split(",", "\n").map { it.trim() }.filter { it.isNotEmpty() }
            val uploadedImageUri = uploadTransactionImages(imageUri)
            for (name in names) {
                val prodId = nextUniqueId()
                val product = Product(
                    id = prodId,
                    productName = name,
                    category = category.trim(),
                    defaultWeight = defaultWeight,
                    imageUri = uploadedImageUri
                )
                val newId = repository.insertProduct(product)
                val insertedProduct = product.copy(id = newId)
                markPendingUpsert(KEY_PENDING_PRODUCT_UPSERTS, KEY_PENDING_PRODUCT_DELETES, newId)
                if (firebaseSyncManager.syncProduct(insertedProduct)) {
                    markUpsertSynced(KEY_PENDING_PRODUCT_UPSERTS, KEY_KNOWN_CLOUD_PRODUCTS, newId)
                }
            }
        }
    }

    fun updateProduct(product: Product) {
        viewModelScope.launch {
            val uploadedImageUri = if (product.imageUri.isNotBlank()) uploadTransactionImages(product.imageUri) else ""
            val updated = product.copy(imageUri = uploadedImageUri)
            repository.updateProduct(updated)
            markPendingUpsert(KEY_PENDING_PRODUCT_UPSERTS, KEY_PENDING_PRODUCT_DELETES, updated.id)
            if (firebaseSyncManager.syncProduct(updated)) {
                markUpsertSynced(KEY_PENDING_PRODUCT_UPSERTS, KEY_KNOWN_CLOUD_PRODUCTS, updated.id)
            }
        }
    }

    fun deleteProduct(product: Product) {
        viewModelScope.launch {
            repository.deleteProduct(product)
            markPendingDelete(KEY_PENDING_PRODUCT_UPSERTS, KEY_PENDING_PRODUCT_DELETES, product.id)
            if (firebaseSyncManager.deleteProduct(product.id)) {
                markDeleteSynced(KEY_PENDING_PRODUCT_DELETES, KEY_KNOWN_CLOUD_PRODUCTS, product.id)
            }
        }
    }

    // Transaction Operations
    fun addTransaction(
        date: String,
        shopId: Long,
        shopName: String,
        type: String,
        weight: Double,
        touch: Double,
        touchAdjustment: Double,
        remarks: String,
        imageUri: String = ""
    ) {
        val pureWeight = PureWeightCalculator.calculate(weight, touch, touchAdjustment)
        viewModelScope.launch {
            val txId = nextUniqueId()
            val hostedImageUri = uploadTransactionImages(imageUri)
            val tx = Transaction(
                id = txId,
                date = date,
                shopId = shopId,
                shopName = shopName,
                type = type,
                weight = weight,
                touch = touch,
                touchAdjustment = touchAdjustment,
                pureWeight = pureWeight,
                remarks = remarks.trim(),
                imageUri = hostedImageUri
            )
            val newId = repository.insertTransaction(tx)
            val insertedTx = tx.copy(id = newId)
            markPendingUpsert(KEY_PENDING_TX_UPSERTS, KEY_PENDING_TX_DELETES, newId)
            if (firebaseSyncManager.syncTransaction(insertedTx)) {
                markUpsertSynced(KEY_PENDING_TX_UPSERTS, KEY_KNOWN_CLOUD_TXS, newId)
            }
        }
    }

    fun updateTransaction(
        id: Long,
        date: String,
        shopId: Long,
        shopName: String,
        type: String,
        weight: Double,
        touch: Double,
        touchAdjustment: Double,
        remarks: String,
        imageUri: String = ""
    ) {
        val pureWeight = PureWeightCalculator.calculate(weight, touch, touchAdjustment)
        viewModelScope.launch {
            val hostedImageUri = uploadTransactionImages(imageUri)
            val tx = Transaction(
                id = id,
                date = date,
                shopId = shopId,
                shopName = shopName,
                type = type,
                weight = weight,
                touch = touch,
                touchAdjustment = touchAdjustment,
                pureWeight = pureWeight,
                remarks = remarks.trim(),
                imageUri = hostedImageUri
            )
            repository.updateTransaction(tx)
            markPendingUpsert(KEY_PENDING_TX_UPSERTS, KEY_PENDING_TX_DELETES, tx.id)
            if (firebaseSyncManager.syncTransaction(tx)) {
                markUpsertSynced(KEY_PENDING_TX_UPSERTS, KEY_KNOWN_CLOUD_TXS, tx.id)
            }
        }
    }

    fun deleteTransaction(transaction: Transaction) {
        viewModelScope.launch {
            repository.deleteTransaction(transaction)
            markPendingDelete(KEY_PENDING_TX_UPSERTS, KEY_PENDING_TX_DELETES, transaction.id)
            if (firebaseSyncManager.deleteTransaction(transaction.id)) {
                markDeleteSynced(KEY_PENDING_TX_DELETES, KEY_KNOWN_CLOUD_TXS, transaction.id)
            }
        }
    }
}
