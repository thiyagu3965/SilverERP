package com.example.data.remote

import android.content.Context
import android.net.Uri
import android.util.Log
import com.example.data.model.Product
import com.example.data.model.Shop
import com.example.data.model.Transaction
import com.google.firebase.FirebaseApp
import com.google.firebase.firestore.DocumentChange
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.ListenerRegistration
import com.google.firebase.storage.FirebaseStorage
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Dns
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.File
import java.net.Inet4Address
import java.net.InetAddress
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import java.util.concurrent.TimeUnit

sealed class SyncStatus {
    object Idle : SyncStatus()
    object Syncing : SyncStatus()
    data class Success(val message: String, val lastSyncedAt: String) : SyncStatus()
    data class Error(val errorMessage: String) : SyncStatus()
}

data class CloudSyncSnapshot(
    val shops: List<Shop>,
    val products: List<Product>,
    val transactions: List<Transaction>
)

class FirebaseSyncManager {

    companion object {
        private const val TAG = "FirebaseSyncManager"
        private const val DEFAULT_PROJECT_ID = "kkysilversalem"
        private const val COLLECTION_SHOPS = "shops"
        private const val COLLECTION_PRODUCTS = "products"
        private const val COLLECTION_TRANSACTIONS = "transactions"
        private const val STORAGE_BUCKET_URL = "gs://kkysilversalem.firebasestorage.app"
        private const val FIRESTORE_SDK_TIMEOUT_MS = 2500L
        private const val REST_POLL_INTERVAL_MS = 12000L

        init {
            // Prefer IPv4 on dual-stack networks where IPv6 blackholes gRPC traffic
            try {
                System.setProperty("java.net.preferIPv4Stack", "true")
                System.setProperty("java.net.preferIPv6Addresses", "false")
            } catch (_: Exception) {
            }
        }

        val ipv4FirstDns: Dns = object : Dns {
            override fun lookup(hostname: String): List<InetAddress> {
                return Dns.SYSTEM.lookup(hostname).sortedBy { addr ->
                    if (addr is Inet4Address) 0 else 1
                }
            }
        }

        val sharedHttpClient: OkHttpClient by lazy {
            OkHttpClient.Builder()
                .dns(ipv4FirstDns)
                .connectTimeout(10, TimeUnit.SECONDS)
                .readTimeout(20, TimeUnit.SECONDS)
                .writeTimeout(20, TimeUnit.SECONDS)
                .build()
        }
    }

    private val httpClient: OkHttpClient
        get() = sharedHttpClient

    @Volatile
    var isGrpcHealthy: Boolean? = null
        private set

    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()

    private val projectId: String
        get() = try {
            FirebaseApp.getInstance().options.projectId ?: DEFAULT_PROJECT_ID
        } catch (_: Exception) {
            DEFAULT_PROJECT_ID
        }

    private val apiKey: String
        get() = try {
            FirebaseApp.getInstance().options.apiKey
        } catch (_: Exception) {
            ""
        }

    private val firestore by lazy { FirebaseFirestore.getInstance() }
    private val storage by lazy {
        try {
            FirebaseStorage.getInstance(STORAGE_BUCKET_URL)
        } catch (e: Exception) {
            FirebaseStorage.getInstance()
        }
    }

    private val _syncStatus = MutableStateFlow<SyncStatus>(SyncStatus.Idle)
    val syncStatus: StateFlow<SyncStatus> = _syncStatus.asStateFlow()

    private var shopListener: ListenerRegistration? = null
    private var productListener: ListenerRegistration? = null
    private var transactionListener: ListenerRegistration? = null
    private var restSyncJob: Job? = null

    private fun getFormattedTime(): String {
        val sdf = SimpleDateFormat("hh:mm a", Locale.getDefault())
        return sdf.format(Date())
    }

    /**
     * Listens for real-time updates from Firebase Firestore across all devices,
     * and performs an IPv4-first REST API bootstrap so devices on broken IPv6 WiFi still sync immediately.
     */
    fun startRealtimeSync(
        onShopsReceived: (List<Shop>) -> Unit,
        onProductsReceived: (List<Product>) -> Unit,
        onTransactionsReceived: (List<Transaction>) -> Unit,
        onShopsRemoved: (List<Long>) -> Unit = {},
        onProductsRemoved: (List<Long>) -> Unit = {},
        onTransactionsRemoved: (List<Long>) -> Unit = {},
        onRestPollCycle: (suspend () -> Unit)? = null
    ) {
        try {
            // 1. Immediate REST sync + periodic REST fallback whenever gRPC is unavailable (e.g. broken IPv6 WiFi)
            restSyncJob?.cancel()
            restSyncJob = CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
                if (onRestPollCycle != null) {
                    onRestPollCycle.invoke()
                } else {
                    val snapshot = pullAllFromRest(updateStatus = true)
                    if (snapshot != null) {
                        if (snapshot.shops.isNotEmpty()) onShopsReceived(snapshot.shops)
                        if (snapshot.products.isNotEmpty()) onProductsReceived(snapshot.products)
                        if (snapshot.transactions.isNotEmpty()) onTransactionsReceived(snapshot.transactions)
                    }
                }

                while (isActive) {
                    delay(REST_POLL_INTERVAL_MS)
                    if (isGrpcHealthy != true) {
                        if (onRestPollCycle != null) {
                            onRestPollCycle.invoke()
                        } else {
                            val snapshot = pullAllFromRest(updateStatus = false)
                            if (snapshot != null) {
                                if (snapshot.shops.isNotEmpty()) onShopsReceived(snapshot.shops)
                                if (snapshot.products.isNotEmpty()) onProductsReceived(snapshot.products)
                                if (snapshot.transactions.isNotEmpty()) onTransactionsReceived(snapshot.transactions)
                                _syncStatus.value = SyncStatus.Success("Cloud sync active", getFormattedTime())
                            }
                        }
                    }
                }
            }

            // 2. Real-time Firestore gRPC listeners (only process confirmed server snapshots, not stale local SDK cache)
            shopListener?.remove()
            shopListener = firestore.collection(COLLECTION_SHOPS)
                .addSnapshotListener { snapshot, error ->
                    if (error != null) {
                        isGrpcHealthy = false
                        Log.e(TAG, "Shops listener error", error)
                        return@addSnapshotListener
                    }
                    if (snapshot != null && !snapshot.metadata.isFromCache) {
                        isGrpcHealthy = true
                        val removedIds = snapshot.documentChanges
                            .filter { it.type == DocumentChange.Type.REMOVED }
                            .mapNotNull { it.document.getLong("id") ?: it.document.id.toLongOrNull() }
                        if (removedIds.isNotEmpty()) {
                            onShopsRemoved(removedIds)
                        }

                        val shopList = snapshot.documents.mapNotNull { doc ->
                            try {
                                Shop(
                                    id = doc.getLong("id") ?: doc.id.toLongOrNull() ?: return@mapNotNull null,
                                    shopName = doc.getString("shopName") ?: "",
                                    ownerName = doc.getString("ownerName") ?: "",
                                    phone = doc.getString("phone") ?: "",
                                    address = doc.getString("address") ?: "",
                                    gstNumber = doc.getString("gstNumber") ?: "",
                                    notes = doc.getString("notes") ?: "",
                                    createdAt = doc.getLong("createdAt") ?: System.currentTimeMillis()
                                )
                            } catch (e: Exception) {
                                Log.e(TAG, "Error parsing shop doc ${doc.id}", e)
                                null
                            }
                        }
                        onShopsReceived(shopList)
                        _syncStatus.value = SyncStatus.Success("Real-time sync active", getFormattedTime())
                    }
                }

            // Listen for Products
            productListener?.remove()
            productListener = firestore.collection(COLLECTION_PRODUCTS)
                .addSnapshotListener { snapshot, error ->
                    if (error != null) {
                        isGrpcHealthy = false
                        Log.e(TAG, "Products listener error", error)
                        return@addSnapshotListener
                    }
                    if (snapshot != null && !snapshot.metadata.isFromCache) {
                        isGrpcHealthy = true
                        val removedIds = snapshot.documentChanges
                            .filter { it.type == DocumentChange.Type.REMOVED }
                            .mapNotNull { it.document.getLong("id") ?: it.document.id.toLongOrNull() }
                        if (removedIds.isNotEmpty()) {
                            onProductsRemoved(removedIds)
                        }

                        val productList = snapshot.documents.mapNotNull { doc ->
                            try {
                                Product(
                                    id = doc.getLong("id") ?: doc.id.toLongOrNull() ?: return@mapNotNull null,
                                    productName = doc.getString("productName") ?: "",
                                    category = doc.getString("category") ?: "",
                                    defaultWeight = doc.getDouble("defaultWeight") ?: 0.0,
                                    imageUri = doc.getString("imageUri") ?: "",
                                    createdAt = doc.getLong("createdAt") ?: System.currentTimeMillis()
                                )
                            } catch (e: Exception) {
                                Log.e(TAG, "Error parsing product doc ${doc.id}", e)
                                null
                            }
                        }
                        onProductsReceived(productList)
                    }
                }

            // Listen for Transactions
            transactionListener?.remove()
            transactionListener = firestore.collection(COLLECTION_TRANSACTIONS)
                .addSnapshotListener { snapshot, error ->
                    if (error != null) {
                        isGrpcHealthy = false
                        Log.e(TAG, "Transactions listener error", error)
                        return@addSnapshotListener
                    }
                    if (snapshot != null && !snapshot.metadata.isFromCache) {
                        isGrpcHealthy = true
                        val removedIds = snapshot.documentChanges
                            .filter { it.type == DocumentChange.Type.REMOVED }
                            .mapNotNull { it.document.getLong("id") ?: it.document.id.toLongOrNull() }
                        if (removedIds.isNotEmpty()) {
                            onTransactionsRemoved(removedIds)
                        }

                        val txList = snapshot.documents.mapNotNull { doc ->
                            try {
                                Transaction(
                                    id = doc.getLong("id") ?: doc.id.toLongOrNull() ?: return@mapNotNull null,
                                    date = doc.getString("date") ?: "",
                                    shopId = doc.getLong("shopId") ?: 0L,
                                    shopName = doc.getString("shopName") ?: "",
                                    type = doc.getString("type") ?: "",
                                    weight = doc.getDouble("weight") ?: 0.0,
                                    touch = doc.getDouble("touch") ?: 0.0,
                                    touchAdjustment = doc.getDouble("touchAdjustment") ?: 0.0,
                                    pureWeight = doc.getDouble("pureWeight") ?: 0.0,
                                    remarks = doc.getString("remarks") ?: "",
                                    imageUri = doc.getString("imageUri") ?: "",
                                    createdAt = doc.getLong("createdAt") ?: System.currentTimeMillis()
                                )
                            } catch (e: Exception) {
                                Log.e(TAG, "Error parsing transaction doc ${doc.id}", e)
                                null
                            }
                        }
                        onTransactionsReceived(txList)
                    }
                }

        } catch (e: Exception) {
            Log.e(TAG, "Failed to initialize realtime sync", e)
            _syncStatus.value = SyncStatus.Error("Firebase sync error: ${e.localizedMessage}")
        }
    }

    fun stopRealtimeSync() {
        restSyncJob?.cancel()
        shopListener?.remove()
        productListener?.remove()
        transactionListener?.remove()
    }

    suspend fun pullAllFromRest(updateStatus: Boolean = false): CloudSyncSnapshot? = withContext(Dispatchers.IO) {
        if (updateStatus) {
            _syncStatus.value = SyncStatus.Syncing
        }
        try {
            val snapshot = coroutineScope {
                val shopsDeferred = async { fetchCollectionDocs(COLLECTION_SHOPS).mapNotNull(::parseShopRestDoc) }
                val productsDeferred = async { fetchCollectionDocs(COLLECTION_PRODUCTS).mapNotNull(::parseProductRestDoc) }
                val txsDeferred = async { fetchCollectionDocs(COLLECTION_TRANSACTIONS).mapNotNull(::parseTransactionRestDoc) }

                CloudSyncSnapshot(
                    shops = shopsDeferred.await(),
                    products = productsDeferred.await(),
                    transactions = txsDeferred.await()
                )
            }
            if (updateStatus) {
                _syncStatus.value = SyncStatus.Success("Real-time sync active", getFormattedTime())
            }
            snapshot
        } catch (e: Exception) {
            Log.e(TAG, "Firestore REST pull failed", e)
            if (updateStatus) {
                _syncStatus.value = SyncStatus.Error(e.localizedMessage ?: "Sync error")
            }
            null
        }
    }

    private fun fetchCollectionDocs(collection: String): List<JSONObject> {
        val docs = mutableListOf<JSONObject>()
        var pageToken: String? = null
        val baseUrl = "https://firestore.googleapis.com/v1/projects/$projectId/databases/(default)/documents/$collection"

        do {
            val urlBuilder = StringBuilder("$baseUrl?pageSize=500")
            if (!pageToken.isNullOrBlank()) {
                urlBuilder.append("&pageToken=").append(URLEncoder.encode(pageToken, "UTF-8"))
            }
            val requestBuilder = Request.Builder().url(urlBuilder.toString()).get()
            if (apiKey.isNotBlank()) {
                requestBuilder.addHeader("x-goog-api-key", apiKey)
            }

            httpClient.newCall(requestBuilder.build()).execute().use { response ->
                if (!response.isSuccessful) {
                    throw IllegalStateException("Firestore REST $collection failed with HTTP ${response.code}")
                }
                val body = response.body?.string() ?: "{}"
                val json = JSONObject(body)
                val array = json.optJSONArray("documents")
                if (array != null) {
                    for (i in 0 until array.length()) {
                        docs.add(array.getJSONObject(i))
                    }
                }
                pageToken = json.optString("nextPageToken").takeIf { it.isNotBlank() }
            }
        } while (pageToken != null)

        return docs
    }

    private fun parseShopRestDoc(doc: JSONObject): Shop? {
        val docId = doc.optString("name").substringAfterLast('/').toLongOrNull()
        val fields = doc.optJSONObject("fields") ?: return null
        val id = readLong(fields, "id", docId ?: -1L).takeIf { it > 0L } ?: docId ?: return null
        return Shop(
            id = id,
            shopName = readString(fields, "shopName"),
            ownerName = readString(fields, "ownerName"),
            phone = readString(fields, "phone"),
            address = readString(fields, "address"),
            gstNumber = readString(fields, "gstNumber"),
            notes = readString(fields, "notes"),
            createdAt = readLong(fields, "createdAt", System.currentTimeMillis())
        )
    }

    private fun parseProductRestDoc(doc: JSONObject): Product? {
        val docId = doc.optString("name").substringAfterLast('/').toLongOrNull()
        val fields = doc.optJSONObject("fields") ?: return null
        val id = readLong(fields, "id", docId ?: -1L).takeIf { it > 0L } ?: docId ?: return null
        return Product(
            id = id,
            productName = readString(fields, "productName"),
            category = readString(fields, "category"),
            defaultWeight = readDouble(fields, "defaultWeight"),
            imageUri = readString(fields, "imageUri"),
            createdAt = readLong(fields, "createdAt", System.currentTimeMillis())
        )
    }

    private fun parseTransactionRestDoc(doc: JSONObject): Transaction? {
        val docId = doc.optString("name").substringAfterLast('/').toLongOrNull()
        val fields = doc.optJSONObject("fields") ?: return null
        val id = readLong(fields, "id", docId ?: -1L).takeIf { it > 0L } ?: docId ?: return null
        return Transaction(
            id = id,
            date = readString(fields, "date"),
            shopId = readLong(fields, "shopId", 0L),
            shopName = readString(fields, "shopName"),
            type = readString(fields, "type"),
            weight = readDouble(fields, "weight"),
            touch = readDouble(fields, "touch"),
            touchAdjustment = readDouble(fields, "touchAdjustment"),
            pureWeight = readDouble(fields, "pureWeight"),
            remarks = readString(fields, "remarks"),
            imageUri = readString(fields, "imageUri"),
            createdAt = readLong(fields, "createdAt", System.currentTimeMillis())
        )
    }

    private fun readString(fields: JSONObject, key: String, fallback: String = ""): String {
        val valueObj = fields.optJSONObject(key) ?: return fallback
        return if (valueObj.has("stringValue")) valueObj.optString("stringValue", fallback) else fallback
    }

    private fun readLong(fields: JSONObject, key: String, fallback: Long = 0L): Long {
        val valueObj = fields.optJSONObject(key) ?: return fallback
        return when {
            valueObj.has("integerValue") -> valueObj.optString("integerValue").toLongOrNull() ?: valueObj.optLong("integerValue", fallback)
            valueObj.has("doubleValue") -> valueObj.optDouble("doubleValue", fallback.toDouble()).toLong()
            else -> fallback
        }
    }

    private fun readDouble(fields: JSONObject, key: String): Double {
        val valueObj = fields.optJSONObject(key) ?: return 0.0
        return when {
            valueObj.has("doubleValue") -> valueObj.optDouble("doubleValue", 0.0)
            valueObj.has("integerValue") -> valueObj.optString("integerValue").toDoubleOrNull() ?: valueObj.optDouble("integerValue", 0.0)
            else -> 0.0
        }
    }

    private fun upsertDocumentViaRest(collection: String, docId: String, fieldsMap: Map<String, Any>): Boolean {
        val fieldsJson = JSONObject()
        fieldsMap.forEach { (key, value) ->
            val typed = JSONObject()
            when (value) {
                is Int -> typed.put("integerValue", value.toString())
                is Long -> typed.put("integerValue", value.toString())
                is Float -> typed.put("doubleValue", value.toDouble())
                is Double -> typed.put("doubleValue", value)
                is Boolean -> typed.put("booleanValue", value)
                else -> typed.put("stringValue", value.toString())
            }
            fieldsJson.put(key, typed)
        }
        val body = JSONObject().put("fields", fieldsJson).toString().toRequestBody(jsonMediaType)
        val url = "https://firestore.googleapis.com/v1/projects/$projectId/databases/(default)/documents/$collection/$docId"
        val requestBuilder = Request.Builder().url(url).patch(body)
        if (apiKey.isNotBlank()) {
            requestBuilder.addHeader("x-goog-api-key", apiKey)
        }
        httpClient.newCall(requestBuilder.build()).execute().use { response ->
            if (!response.isSuccessful) {
                val errBody = response.body?.string() ?: ""
                Log.e(TAG, "REST PATCH $collection/$docId failed HTTP ${response.code}: $errBody")
                return false
            }
            return true
        }
    }

    private fun deleteDocumentViaRest(collection: String, docId: String): Boolean {
        val url = "https://firestore.googleapis.com/v1/projects/$projectId/databases/(default)/documents/$collection/$docId"
        val requestBuilder = Request.Builder().url(url).delete()
        if (apiKey.isNotBlank()) {
            requestBuilder.addHeader("x-goog-api-key", apiKey)
        }
        httpClient.newCall(requestBuilder.build()).execute().use { response ->
            if (!response.isSuccessful && response.code != 404) {
                val errBody = response.body?.string() ?: ""
                Log.e(TAG, "REST DELETE $collection/$docId failed HTTP ${response.code}: $errBody")
                return false
            }
            return true
        }
    }

    private suspend fun writeDocumentWithFallback(collection: String, docId: String, map: Map<String, Any>) {
        val sdkSucceeded = if (isGrpcHealthy != false) {
            try {
                withTimeoutOrNull(FIRESTORE_SDK_TIMEOUT_MS) {
                    firestore.collection(collection).document(docId).set(map).await()
                    isGrpcHealthy = true
                    true
                } ?: run {
                    isGrpcHealthy = false
                    Log.w(TAG, "Firestore SDK write timed out for $collection/$docId, switching to REST fallback")
                    false
                }
            } catch (e: Exception) {
                isGrpcHealthy = false
                Log.w(TAG, "Firestore SDK write failed for $collection/$docId, switching to REST fallback", e)
                false
            }
        } else {
            false
        }

        if (!sdkSucceeded) {
            val restOk = upsertDocumentViaRest(collection, docId, map)
            if (!restOk) {
                throw IllegalStateException("Failed to sync $collection/$docId via SDK and REST")
            }
        }
    }

    private suspend fun deleteDocumentWithFallback(collection: String, docId: String): Boolean {
        val sdkSucceeded = if (isGrpcHealthy != false) {
            try {
                withTimeoutOrNull(FIRESTORE_SDK_TIMEOUT_MS) {
                    firestore.collection(collection).document(docId).delete().await()
                    isGrpcHealthy = true
                    true
                } ?: run {
                    isGrpcHealthy = false
                    Log.w(TAG, "Firestore SDK delete timed out for $collection/$docId, switching to REST fallback")
                    false
                }
            } catch (e: Exception) {
                isGrpcHealthy = false
                Log.w(TAG, "Firestore SDK delete failed for $collection/$docId, switching to REST fallback", e)
                false
            }
        } else {
            false
        }

        if (!sdkSucceeded) {
            return deleteDocumentViaRest(collection, docId)
        }
        return true
    }

    /**
     * Upserts a Shop to Firebase Firestore
     */
    suspend fun syncShop(shop: Shop): Boolean = withContext(Dispatchers.IO) {
        try {
            val map = hashMapOf<String, Any>(
                "id" to shop.id,
                "shopName" to shop.shopName,
                "ownerName" to shop.ownerName,
                "phone" to shop.phone,
                "address" to shop.address,
                "gstNumber" to shop.gstNumber,
                "notes" to shop.notes,
                "createdAt" to shop.createdAt,
                "updatedAt" to System.currentTimeMillis()
            )
            writeDocumentWithFallback(COLLECTION_SHOPS, shop.id.toString(), map)
            _syncStatus.value = SyncStatus.Success("Synced to Firebase", getFormattedTime())
            true
        } catch (e: Exception) {
            Log.e(TAG, "Error syncing shop ${shop.id}", e)
            _syncStatus.value = SyncStatus.Error(e.localizedMessage ?: "Sync error")
            false
        }
    }

    /**
     * Deletes a Shop from Firebase Firestore
     */
    suspend fun deleteShop(shopId: Long): Boolean = withContext(Dispatchers.IO) {
        try {
            deleteDocumentWithFallback(COLLECTION_SHOPS, shopId.toString())
        } catch (e: Exception) {
            Log.e(TAG, "Error deleting shop $shopId", e)
            false
        }
    }

    /**
     * Upserts a Product to Firebase Firestore
     */
    suspend fun syncProduct(product: Product): Boolean = withContext(Dispatchers.IO) {
        try {
            val map = hashMapOf<String, Any>(
                "id" to product.id,
                "productName" to product.productName,
                "category" to product.category,
                "defaultWeight" to product.defaultWeight,
                "imageUri" to product.imageUri,
                "createdAt" to product.createdAt,
                "updatedAt" to System.currentTimeMillis()
            )
            writeDocumentWithFallback(COLLECTION_PRODUCTS, product.id.toString(), map)
            true
        } catch (e: Exception) {
            Log.e(TAG, "Error syncing product ${product.id}", e)
            false
        }
    }

    /**
     * Deletes a Product from Firebase Firestore
     */
    suspend fun deleteProduct(productId: Long): Boolean = withContext(Dispatchers.IO) {
        try {
            deleteDocumentWithFallback(COLLECTION_PRODUCTS, productId.toString())
        } catch (e: Exception) {
            Log.e(TAG, "Error deleting product $productId", e)
            false
        }
    }

    /**
     * Upserts a Transaction to Firebase Firestore
     */
    suspend fun syncTransaction(transaction: Transaction): Boolean = withContext(Dispatchers.IO) {
        try {
            val map = hashMapOf<String, Any>(
                "id" to transaction.id,
                "date" to transaction.date,
                "shopId" to transaction.shopId,
                "shopName" to transaction.shopName,
                "type" to transaction.type,
                "weight" to transaction.weight,
                "touch" to transaction.touch,
                "touchAdjustment" to transaction.touchAdjustment,
                "pureWeight" to transaction.pureWeight,
                "remarks" to transaction.remarks,
                "imageUri" to transaction.imageUri,
                "createdAt" to transaction.createdAt,
                "updatedAt" to System.currentTimeMillis()
            )
            writeDocumentWithFallback(COLLECTION_TRANSACTIONS, transaction.id.toString(), map)
            _syncStatus.value = SyncStatus.Success("Synced to Firebase", getFormattedTime())
            true
        } catch (e: Exception) {
            Log.e(TAG, "Error syncing transaction ${transaction.id}", e)
            _syncStatus.value = SyncStatus.Error(e.localizedMessage ?: "Sync error")
            false
        }
    }

    /**
     * Deletes a Transaction from Firebase Firestore
     */
    suspend fun deleteTransaction(transactionId: Long): Boolean = withContext(Dispatchers.IO) {
        try {
            deleteDocumentWithFallback(COLLECTION_TRANSACTIONS, transactionId.toString())
        } catch (e: Exception) {
            Log.e(TAG, "Error deleting transaction $transactionId", e)
            false
        }
    }

    /**
     * Bulk Sync all local data to Firebase concurrently
     */
    suspend fun syncAllData(
        shops: List<Shop>,
        products: List<Product>,
        transactions: List<Transaction>
    ): Boolean = withContext(Dispatchers.IO) {
        _syncStatus.value = SyncStatus.Syncing
        val semaphore = Semaphore(6)
        val results = coroutineScope {
            val shopJobs = shops.map { shop ->
                async { semaphore.withPermit { syncShop(shop) } }
            }
            val productJobs = products.map { prod ->
                async { semaphore.withPermit { syncProduct(prod) } }
            }
            val txJobs = transactions.map { tx ->
                async { semaphore.withPermit { syncTransaction(tx) } }
            }
            (shopJobs + productJobs + txJobs).awaitAll()
        }
        val allOk = results.all { it }
        if (allOk) {
            _syncStatus.value = SyncStatus.Success("All data synced live", getFormattedTime())
        }
        allOk
    }

    /**
     * Uploads local image URI (content:// or file://) to Firebase Storage.
     * If Firebase Storage upload succeeds, returns the public download URL.
     * If Firebase Storage fails or is restricted, compresses and returns a Base64 data URI
     * (data:image/jpeg;base64,...) so the photo reflects instantly on all synced devices & web!
     */
    suspend fun uploadImageToStorage(context: Context, localUriString: String): String = withContext(Dispatchers.IO) {
        if (localUriString.isBlank() || localUriString.startsWith("http://") || localUriString.startsWith("https://") || localUriString.startsWith("data:image/")) {
            return@withContext localUriString
        }

        val uri = Uri.parse(localUriString)
        val bytes = try {
            if (localUriString.startsWith("content://")) {
                context.contentResolver.openInputStream(uri)?.use { it.readBytes() }
            } else if (localUriString.startsWith("file://")) {
                File(uri.path ?: "").inputStream().use { it.readBytes() }
            } else null
        } catch (e: Exception) {
            Log.e(TAG, "Error reading image bytes for $localUriString", e)
            null
        }

        if (bytes == null || bytes.isEmpty()) {
            return@withContext localUriString
        }

        // Try uploading to Supabase Storage first
        try {
            val filename = "proofs/${UUID.randomUUID()}.jpg"
            val uploadUrl = "${SupabaseSyncManager.SUPABASE_URL}/storage/v1/object/${SupabaseSyncManager.STORAGE_BUCKET}/$filename"
            val mediaType = "image/jpeg".toMediaType()
            val requestBody = bytes.toRequestBody(mediaType)

            val request = Request.Builder()
                .url(uploadUrl)
                .post(requestBody)
                .addHeader("apikey", SupabaseSyncManager.SUPABASE_KEY)
                .addHeader("Authorization", "Bearer ${SupabaseSyncManager.SUPABASE_KEY}")
                .addHeader("Content-Type", "image/jpeg")
                .build()

            httpClient.newCall(request).execute().use { response ->
                if (response.isSuccessful || response.code == 200 || response.code == 201) {
                    val publicUrl = "${SupabaseSyncManager.SUPABASE_URL}/storage/v1/object/public/${SupabaseSyncManager.STORAGE_BUCKET}/$filename"
                    Log.d(TAG, "Successfully uploaded image to Supabase Storage: $publicUrl")
                    return@withContext publicUrl
                } else {
                    Log.d(TAG, "Supabase Storage upload returned code ${response.code}")
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Supabase Storage upload fallback check", e)
        }

        // Try uploading to Firebase Storage second
        try {
            val filename = "proofs/${UUID.randomUUID()}.jpg"
            val ref = storage.reference.child(filename)
            val uploadTask = ref.putBytes(bytes).await()
            val downloadUrl = ref.downloadUrl.await().toString()
            Log.d(TAG, "Successfully uploaded image to Firebase Storage: $downloadUrl")
            return@withContext downloadUrl
        } catch (e: Exception) {
            Log.e(TAG, "Firebase Storage upload failed/unconfigured, converting to compressed Base64 data URI", e)
        }

        // Fallback: Compress bitmap & convert to Base64 Data URI so all synced devices can view it
        return@withContext try {
            val originalBitmap = android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
            if (originalBitmap != null) {
                val maxDimension = 800
                val width = originalBitmap.width
                val height = originalBitmap.height
                val scale = if (width > maxDimension || height > maxDimension) {
                    maxDimension.toFloat() / Math.max(width, height)
                } else 1.0f

                val scaledBitmap = if (scale < 1.0f) {
                    android.graphics.Bitmap.createScaledBitmap(originalBitmap, (width * scale).toInt(), (height * scale).toInt(), true)
                } else {
                    originalBitmap
                }

                val outputStream = java.io.ByteArrayOutputStream()
                scaledBitmap.compress(android.graphics.Bitmap.CompressFormat.JPEG, 70, outputStream)
                val compressedArray = outputStream.toByteArray()
                val base64 = android.util.Base64.encodeToString(compressedArray, android.util.Base64.NO_WRAP)
                "data:image/jpeg;base64,$base64"
            } else {
                localUriString
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed Base64 conversion fallback", e)
            localUriString
        }
    }
}
