package com.aura.assistant.sync

import android.app.Activity
import android.app.KeyguardManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.AudioManager
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.content.ComponentName
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import com.aura.assistant.IshaAccessibilityService
import com.aura.assistant.auth.IshaAuthManager
import com.google.firebase.Timestamp
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.firestore.DocumentSnapshot
import com.google.firebase.firestore.FieldValue
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.ListenerRegistration
import com.google.firebase.firestore.MetadataChanges
import com.google.firebase.firestore.Source
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.MessageDigest
import java.security.Signature
import java.security.spec.X509EncodedKeySpec
import java.util.Date
import java.util.UUID

data class RemoteExecutionResult(val success: Boolean, val targetDeviceName: String, val message: String)

object IshaCrossDeviceBridge {
    private const val KEY = "isha_paired_commands_v2"
    private const val EXPIRY_MS = 300_000L
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val runner = Mutex()
    private var inbox: ListenerRegistration? = null
    private var initialized = false
    private val myId get() = IshaDeviceRegistry.getDeviceId()
    private val uid get() = runCatching { FirebaseAuth.getInstance().currentUser }.getOrNull()
        ?.takeUnless { it.isAnonymous }?.uid
        ?.takeIf { it == IshaAuthManager.sessionState.value.uid }
    private val db get() = FirebaseFirestore.getInstance()
    private val _activity = MutableStateFlow<List<String>>(emptyList())
    val activity = _activity.asStateFlow()
    private var outgoing: ListenerRegistration? = null
    private val latestResults = linkedMapOf<String, String>()
    private val lockedTargets = linkedMapOf<String, Pair<String, Long>>()

    private fun layout(account: String) = db.collection("pairedAccounts").document(account)
    private fun device(account: String, id: String) = layout(account).collection("installations").document(id)
    private fun inbox(account: String, id: String) = device(account, id).collection("commands")
    private fun approvals(account: String, from: String, to: String) =
        device(account, from).collection("approvals").document(to)
    private fun prefs(context: Context) = context.getSharedPreferences(KEY, Context.MODE_PRIVATE)
    private fun trustKey(account: String, peer: String) = "peer:$account:$peer"

    private fun encode(bytes: ByteArray) = Base64.encodeToString(bytes, Base64.NO_WRAP)
    private fun decode(value: String) = Base64.decode(value, Base64.NO_WRAP)
    private fun fingerprint(key: String) = MessageDigest.getInstance("SHA-256").digest(decode(key))
        .joinToString("") { "%02X".format(it.toInt() and 255) }

    @Synchronized
    private fun keystore(): KeyStore {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        if (!store.containsAlias(KEY)) {
            KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, "AndroidKeyStore").apply {
                initialize(KeyGenParameterSpec.Builder(KEY, KeyProperties.PURPOSE_SIGN)
                    .setDigests(KeyProperties.DIGEST_SHA256).build())
                generateKeyPair()
            }
        }
        return store
    }

    private fun publicKey() = encode(keystore().getCertificate(KEY).publicKey.encoded)
    private fun sign(payload: String) = encode(Signature.getInstance("SHA256withECDSA").run {
        initSign(keystore().getKey(KEY, null) as java.security.PrivateKey)
        update(payload.toByteArray(Charsets.UTF_8))
        sign()
    })
    private fun verify(key: String, payload: String, signature: String) = runCatching {
        Signature.getInstance("SHA256withECDSA").run {
            initVerify(KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(decode(key))))
            update(payload.toByteArray(Charsets.UTF_8))
            verify(decode(signature))
        }
    }.getOrDefault(false)

    fun ownFingerprint(): String = fingerprint(publicKey())
    fun isApprovedLocally(context: Context, id: String) =
        uid?.let { prefs(context).contains(trustKey(it, id)) } == true

    fun allowsAppLaunch(context: Context, peer: String): Boolean =
        uid?.let { prefs(context).getBoolean("apps:$it:$peer", false) } == true

    fun setAllowsAppLaunch(context: Context, peer: String, enabled: Boolean) {
        val account = uid ?: return
        if (isApprovedLocally(context, peer)) prefs(context).edit().putBoolean("apps:$account:$peer", enabled).apply()
    }

    private fun approvalPayload(account: String, from: String, to: String, fromKey: String, toKey: String, nonce: String) =
        JSONArray(listOf(account, from, to, fromKey, toKey, nonce)).toString()

    suspend fun approve(context: Context, peer: String, peerFingerprint: String) = withContext(Dispatchers.IO) {
        val account = checkNotNull(uid) { "Sign in to Firebase on both phones." }
        require(peer != myId)
        val peerKey = checkNotNull(device(account, peer).get(Source.SERVER).await().getString("key")) {
            "Open Paired Devices on the other phone first."
        }
        require(fingerprint(peerKey) == peerFingerprint.filterNot(Char::isWhitespace).uppercase()) {
            "The fingerprint does not match the other phone."
        }
        val nonce = UUID.randomUUID().toString()
        approvals(account, myId, peer).set(mapOf(
            "nonce" to nonce,
            "signature" to sign(approvalPayload(account, myId, peer, publicKey(), peerKey, nonce))
        )).await()
        check(prefs(context).edit().putString(trustKey(account, peer), peerKey).commit())
    }

    suspend fun unpair(context: Context, peer: String) = withContext(Dispatchers.IO) {
        val account = checkNotNull(uid)
        prefs(context).edit().remove(trustKey(account, peer)).remove("apps:$account:$peer").apply()
        approvals(account, myId, peer).delete().await()
    }

    // Both approvals are required. A changed approval invalidates previously queued commands.
    private suspend fun pairing(context: Context, account: String, peer: String): Pair<String, String>? {
        val own = publicKey()
        val other = prefs(context).getString(trustKey(account, peer), null) ?: return null
        val local = approvals(account, myId, peer).get(Source.SERVER).await()
        val remote = approvals(account, peer, myId).get(Source.SERVER).await()
        val localNonce = local.getString("nonce") ?: return null
        val remoteNonce = remote.getString("nonce") ?: return null
        if (!verify(own, approvalPayload(account, myId, peer, own, other, localNonce), local.getString("signature").orEmpty()) ||
            !verify(other, approvalPayload(account, peer, myId, other, own, remoteNonce), remote.getString("signature").orEmpty())) {
            return null
        }
        return other to listOf(localNonce, remoteNonce).sorted().joinToString("/")
    }

    @Synchronized
    fun init(context: Context) {
        if (initialized) return
        if (com.google.firebase.FirebaseApp.getApps(context).isEmpty()) return
        initialized = true
        val app = context.applicationContext
        app.getSharedPreferences("cross_device_creds", Context.MODE_PRIVATE).edit().clear().apply()
        com.aura.assistant.ai.IshaMemoryManager.clearDeviceCredentials(app)
        IshaAuthManager.init(app)
        IshaDeviceRegistry.init(app)
        val unlocked = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) = resumeUnlocked(app)
        }
        androidx.core.content.ContextCompat.registerReceiver(
            app, unlocked, IntentFilter(Intent.ACTION_USER_PRESENT),
            androidx.core.content.ContextCompat.RECEIVER_NOT_EXPORTED
        )
        scope.launch {
            FirebaseAuth.getInstance().addAuthStateListener { startInboxListener(app) }
            IshaAuthManager.sessionState.collect { startInboxListener(app) }
        }
    }

    fun startInboxListener(context: Context) {
        val app = context.applicationContext
        Handler(Looper.getMainLooper()).post {
            val account = uid
            if (account == listeningAccount && inbox != null) return@post
            inbox?.remove()
            outgoing?.remove()
            inbox = null
            listeningAccount = account
            synchronized(latestResults) { latestResults.clear(); lockedTargets.clear(); _activity.value = emptyList() }
            if (account == null || myId.isBlank()) return@post
            scope.launch {
                runCatching { device(account, myId).set(mapOf("key" to publicKey())).await() }
            }
            inbox = inbox(account, myId).whereIn("status", listOf("PENDING", "LOCKED"))
                .addSnapshotListener(MetadataChanges.INCLUDE) { snapshot, _ ->
                    if (snapshot != null && !snapshot.metadata.isFromCache) {
                        snapshot.documents.filterNot { it.metadata.hasPendingWrites() }.forEach { enqueue(app, account, it) }
                    }
                }
            outgoing = layout(account).collection("sent").whereEqualTo("source", myId)
                .addSnapshotListener { snapshot, _ ->
                    snapshot?.documents?.forEach { sent ->
                        val target = sent.getString("target") ?: return@forEach
                        scope.launch {
                            runCatching {
                                val command = inbox(account, target).document(sent.id).get(Source.SERVER).await()
                                if (uid == account) showResult(command, sent.getString("label").orEmpty())
                            }
                        }
                    }
                }
        }
    }

    private var listeningAccount: String? = null

    fun resumeUnlocked(context: Context) {
        val account = uid ?: return
        scope.launch {
            runCatching {
                inbox(account, myId).whereEqualTo("status", "LOCKED").get(Source.SERVER).await()
                    .documents.forEach { enqueue(context.applicationContext, account, it) }
            }
        }
    }

    private fun enqueue(context: Context, account: String, doc: DocumentSnapshot) {
        scope.launch {
            try {
                runner.withLock { receive(context, account, doc) }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                android.util.Log.w(KEY, "Could not process paired command", error)
            }
        }
    }

    private fun payload(account: String, source: String, target: String, id: String, expiry: Long, pair: String, steps: String) =
        JSONArray(listOf(account, source, target, id, expiry, pair, steps)).toString()

    private suspend fun receive(context: Context, account: String, snapshot: DocumentSnapshot) {
        if (uid != account) return
        val doc = snapshot.reference.get(Source.SERVER).await()
        val source = doc.getString("source") ?: return
        if (doc.getString("target") != myId || source == myId) return
        val status = doc.getString("status") ?: return
        if (status !in listOf("PENDING", "LOCKED")) return
        val expiry = doc.getTimestamp("expires")?.toDate()?.time ?: return
        val encoded = doc.getString("steps") ?: return
        val pair = pairing(context, account, source) ?: return
        if (pair.second != doc.getString("pair") || !verify(pair.first,
                payload(account, source, myId, doc.id, expiry, pair.second, encoded),
                doc.getString("signature").orEmpty())) return
        if (System.currentTimeMillis() >= expiry) return
        val steps = parse(encoded) ?: return
        val cursor = doc.getLong("cursor")?.toInt() ?: return
        if (cursor !in steps.indices) return
        val ledger = context.getSharedPreferences("isha_paired_step_claims", Context.MODE_PRIVATE)
        if ((0 until cursor).any { !ledger.contains("$account:${doc.id}:$it:done") }) return
        val claimKey = "$account:${doc.id}:$cursor"
        if (ledger.contains(claimKey)) return
        val keyguard = context.getSystemService(KeyguardManager::class.java)
        val step = steps[cursor]
        val appAllowed = !step.startsWith("open:") || allowsAppLaunch(context, source)
        if (appAllowed && step.startsWith("open:") && keyguard.isKeyguardLocked) {
            if (status != "LOCKED") {
                val report = listOf(doc.getString("result").orEmpty(), "Phone locked. Routine paused.")
                    .filter(String::isNotBlank).joinToString("\n")
                doc.reference.update("status", "LOCKED", "result", report).await()
                if (!keyguard.isDeviceSecure) {
                    withContext(Dispatchers.Main) {
                        IshaAccessibilityService.instance?.startActivity(
                            Intent(context, IshaPairedUnlockActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        )
                    }
                }
            }
            return
        }
        val claimed = db.runTransaction { transaction ->
            val current = transaction.get(doc.reference)
            if (current.getLong("cursor") != cursor.toLong() || current.getString("status") != status) false
            else {
                transaction.update(doc.reference, "status", "RUNNING")
                true
            }
        }.await()
        if (!claimed || uid != account || System.currentTimeMillis() >= expiry ||
            pairing(context, account, source)?.second != pair.second) return
        // Persist the claim before touching Android. After an interrupted execution,
        // the same signed command can never run this step a second time.
        val now = System.currentTimeMillis()
        val edit = ledger.edit()
        ledger.all.filterValues { it is Long && it <= now }.keys.forEach { edit.remove(it) }
        if (!edit.putLong(claimKey, expiry).commit()) return
        val result = if (appAllowed && (!step.startsWith("open:") || allowsAppLaunch(context, source))) {
            runStep(context, step)
        } else {
            false to "Allow this paired phone to open apps in the target’s Paired Devices settings."
        }
        val previous = doc.getString("result").orEmpty().lineSequence().filterNot {
            it == "Phone locked. Routine paused."
        }.joinToString("\n")
        val report = listOf(previous, "${cursor + 1}. ${result.second}").filter(String::isNotBlank).joinToString("\n")
        val next = cursor + 1
        val newStatus = when {
            !result.first -> "FAILED"
            next == steps.size -> "COMPLETED"
            else -> "PENDING"
        }
        if (result.first && !ledger.edit().putLong("$claimKey:done", expiry).commit()) return
        doc.reference.update("cursor", next, "status", newStatus, "result", report).await()
    }

    // A small declarative grammar shared by local and paired routines.
    private fun parse(encoded: String): List<String>? = runCatching {
        val array = JSONArray(encoded)
        require(array.length() in 1..8)
        List(array.length()) { index ->
            array.getString(index).also { step ->
                require(step in setOf("torch:on", "torch:off", "pause", "unlock") ||
                    step.matches(Regex("volume:(100|[1-9]?[0-9])")) ||
                    step.matches(Regex("open:[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*)+")) && step.length <= 150)
                require(step != "unlock" || array.length() == 1)
            }
        }
    }.getOrNull()

    fun validRoutine(steps: List<String>): Boolean =
        "unlock" !in steps && parse(JSONArray(steps).toString()) != null

    suspend fun runLocal(context: Context, steps: List<String>): RemoteExecutionResult {
        if (!validRoutine(steps)) return RemoteExecutionResult(false, "This phone", "Invalid routine.")
        val results = mutableListOf<String>()
        for (step in steps) {
            val (success, message) = runStep(context, step)
            results += "${results.size + 1}. $message"
            if (!success) return RemoteExecutionResult(false, "This phone", results.joinToString("\n"))
        }
        return RemoteExecutionResult(true, "This phone", results.joinToString("\n"))
    }

    private suspend fun runStep(context: Context, step: String): Pair<Boolean, String> = withContext(Dispatchers.Main) {
        try {
            when {
                step.startsWith("volume:") -> {
                    val audio = context.getSystemService(AudioManager::class.java)
                    if (audio.isVolumeFixed) return@withContext false to "This phone uses fixed media volume."
                    val max = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
                    val level = (max * step.substringAfter(':').toInt() + 50) / 100
                    audio.setStreamVolume(AudioManager.STREAM_MUSIC, level, 0)
                    val verified = audio.getStreamVolume(AudioManager.STREAM_MUSIC) == level
                    verified to if (verified) "Media volume set to $level/$max." else "Media volume could not be verified."
                }
                step.startsWith("torch:") -> {
                    val camera = context.getSystemService(CameraManager::class.java)
                    val id = camera.cameraIdList.firstOrNull {
                        camera.getCameraCharacteristics(it).get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
                    } ?: return@withContext false to "This phone has no available flashlight."
                    val enabled = step.endsWith(":on")
                    val verified = verifyTorch(camera, id, enabled)
                    verified to if (verified) "Flashlight ${if (enabled) "on" else "off"}." else "Flashlight state could not be verified."
                }
                step == "pause" -> {
                    val manager = context.getSystemService(MediaSessionManager::class.java)
                    val listener = ComponentName(context, com.aura.assistant.IshaNotificationListenerService::class.java)
                    val sessions = try {
                        manager.getActiveSessions(listener)
                    } catch (_: SecurityException) {
                        return@withContext false to "Enable ISHA notification access to verify media playback."
                    }
                    val controller = sessions.firstOrNull { it.playbackState?.state == PlaybackState.STATE_PLAYING }
                        ?: return@withContext true to "No active playback to pause."
                    controller.transportControls.pause()
                    val verified = kotlinx.coroutines.withTimeoutOrNull(2_000) {
                        while (controller.playbackState?.state !in listOf(PlaybackState.STATE_PAUSED, PlaybackState.STATE_STOPPED)) {
                            kotlinx.coroutines.delay(150)
                        }
                        true
                    } == true
                    verified to if (verified) "Media paused." else "Media pause could not be verified."
                }
                step == "unlock" -> postUnlock(context)
                step.startsWith("open:") -> {
                    if (context.getSystemService(KeyguardManager::class.java).isKeyguardLocked) {
                        return@withContext false to "Phone locked. Unlock it on the target."
                    }
                    val service = IshaAccessibilityService.instance
                        ?: return@withContext false to "Enable ISHA Accessibility on the target."
                    val pkg = step.substringAfter(':')
                    val intent = context.packageManager.getLaunchIntentForPackage(pkg)
                        ?: return@withContext false to "App $pkg is unavailable."
                    service.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                    val verified = kotlinx.coroutines.withTimeoutOrNull(3_000) {
                        while (service.rootInActiveWindow?.packageName?.toString() != pkg) kotlinx.coroutines.delay(150)
                        true
                    } == true
                    verified to if (verified) "Opened $pkg." else "Android did not confirm $pkg in the foreground."
                }
                else -> false to "Unsupported control."
            }
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            false to (error.localizedMessage ?: "Android rejected this control.")
        }
    }

    private suspend fun verifyTorch(camera: CameraManager, id: String, enabled: Boolean): Boolean {
        val changes = kotlinx.coroutines.channels.Channel<Boolean>(kotlinx.coroutines.channels.Channel.CONFLATED)
        val callback = object : CameraManager.TorchCallback() {
            override fun onTorchModeChanged(cameraId: String, on: Boolean) {
                if (cameraId == id) changes.trySend(on)
            }
        }
        camera.registerTorchCallback(callback, Handler(Looper.getMainLooper()))
        return try {
            camera.setTorchMode(id, enabled)
            kotlinx.coroutines.withTimeoutOrNull(2_000) {
                while (changes.receive() != enabled) Unit
                true
            } == true
        } finally {
            camera.unregisterTorchCallback(callback)
            changes.close()
        }
    }

    private fun postUnlock(context: Context): Pair<Boolean, String> {
        val keyguard = context.getSystemService(KeyguardManager::class.java)
        if (!keyguard.isKeyguardLocked) {
            resumeUnlocked(context)
            return true to "Phone is already unlocked."
        }
        val notifications = context.getSystemService(NotificationManager::class.java)
        if (!notifications.areNotificationsEnabled()) return false to "Enable ISHA notifications on the target."
        val channel = NotificationChannel("isha_unlock", "Paired device unlock requests", NotificationManager.IMPORTANCE_HIGH)
        notifications.createNotificationChannel(channel)
        if (notifications.getNotificationChannel(channel.id).importance == NotificationManager.IMPORTANCE_NONE) {
            return false to "Enable the Paired device unlock requests notification channel."
        }
        val intent = Intent(context, IshaPairedUnlockActivity::class.java)
        val pending = PendingIntent.getActivity(context, 0, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        notifications.notify(7201, android.app.Notification.Builder(context, channel.id)
            .setSmallIcon(android.R.drawable.ic_lock_lock)
            .setContentTitle("Unlock this phone to continue ISHA")
            .setContentText("Tap to use Android's unlock prompt.")
            .setVisibility(android.app.Notification.VISIBILITY_PRIVATE)
            .setContentIntent(pending).setAutoCancel(true).build())
        return true to "Unlock notification posted on the target phone."
    }

    suspend fun sendRoutine(context: Context, alias: String, steps: List<String>): RemoteExecutionResult =
        withContext(Dispatchers.IO) {
            val matches = IshaDeviceRegistry.getOtherDevices().filter {
                it.deviceAlias.equals(alias.trim(), true) || it.deviceName.equals(alias.trim(), true)
            }
            if (matches.size != 1) return@withContext RemoteExecutionResult(false, alias,
                if (matches.isEmpty()) "Device not found. Use its name from Paired Devices." else "More than one device matches. Rename one phone and try again.")
            val target = matches.single()
            try {
                val account = checkNotNull(uid) { "Sign in to Firebase first." }
                val pair = checkNotNull(pairing(context, account, target.deviceId)) { "Approve pairing on both phones first." }
                val encoded = JSONArray(steps).toString()
                require(parse(encoded) != null) { "Unsupported routine step." }
                val id = UUID.randomUUID().toString()
                val expiry = System.currentTimeMillis() + EXPIRY_MS
                val reference = inbox(account, target.deviceId).document(id)
                db.batch().apply {
                    set(reference, mapOf(
                        "source" to myId, "target" to target.deviceId, "steps" to encoded, "pair" to pair.second,
                        "created" to FieldValue.serverTimestamp(), "expires" to Timestamp(Date(expiry)),
                        "signature" to sign(payload(account, myId, target.deviceId, id, expiry, pair.second, encoded)),
                        "status" to "PENDING", "cursor" to 0, "result" to ""
                    ))
                    set(layout(account).collection("sent").document(id), mapOf(
                        "source" to myId, "target" to target.deviceId, "label" to target.deviceAlias
                    ))
                }.commit().await()
                watch(reference, target.deviceAlias, account)
                val immediate = kotlinx.coroutines.withTimeoutOrNull(3_000) {
                    while (true) {
                        val command = reference.get(Source.SERVER).await()
                        val status = command.getString("status")
                        val result = command.getString("result").orEmpty()
                        when (status) {
                            "LOCKED" -> return@withTimeoutOrNull RemoteExecutionResult(
                                false, target.deviceAlias, "Boss, ${target.deviceAlias} locked hai. Routine pause hai.\n$result"
                            )
                            "COMPLETED", "FAILED" -> return@withTimeoutOrNull RemoteExecutionResult(
                                status == "COMPLETED", target.deviceAlias, result
                            )
                        }
                        kotlinx.coroutines.delay(450)
                    }
                    @Suppress("UNREACHABLE_CODE")
                    null
                }
                immediate ?: RemoteExecutionResult(true, target.deviceAlias, "Queued for ${target.deviceAlias}. Check Paired Devices for results.")
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                RemoteExecutionResult(false, alias, error.localizedMessage ?: "Could not queue the command.")
            }
        }

    private fun watch(reference: com.google.firebase.firestore.DocumentReference, name: String, account: String) {
        val listener = reference.addSnapshotListener { snapshot, _ ->
            if (snapshot != null && uid == account) showResult(snapshot, name)
        }
        Handler(Looper.getMainLooper()).postDelayed({
            listener.remove()
            if (uid == account) scope.launch {
                runCatching { showResult(reference.get(Source.SERVER).await(), name) }
            }
        }, EXPIRY_MS)
    }

    fun lockedTarget(): String? = synchronized(latestResults) {
        lockedTargets.values.filter { it.second > System.currentTimeMillis() }
            .map { it.first }.distinct().singleOrNull()
    }

    private fun showResult(snapshot: DocumentSnapshot, name: String) {
        val stored = snapshot.getString("status") ?: return
        val status = if (stored in listOf("PENDING", "LOCKED", "RUNNING") &&
            (snapshot.getTimestamp("expires")?.toDate()?.time ?: Long.MAX_VALUE) <= System.currentTimeMillis()) "EXPIRED" else stored
        val result = snapshot.getString("result").orEmpty()
        synchronized(latestResults) {
            if (status == "LOCKED") {
                lockedTargets[snapshot.id] = name to (snapshot.getTimestamp("expires")?.toDate()?.time ?: 0L)
            } else {
                lockedTargets.remove(snapshot.id)
            }
            latestResults[snapshot.id] = "$name · $status${if (result.isBlank()) "" else "\n$result"}"
            if (latestResults.size > 20) latestResults.remove(latestResults.keys.first())
            _activity.value = latestResults.values.toList().asReversed()
        }
    }

    @Suppress("UNUSED_PARAMETER")
    suspend fun dispatchRemoteCommand(
        context: Context, targetDeviceQuery: String, action: String, params: Map<String, Any>, rawPrompt: String
    ): RemoteExecutionResult {
        val step = when (action.lowercase()) {
            "turn_on_flashlight" -> "torch:on"
            "turn_off_flashlight" -> "torch:off"
            "toggle_flashlight" -> when (params["state"]?.toString()) {
                "on" -> "torch:on"
                "off" -> "torch:off"
                else -> when (params["enable"]) {
                    true -> "torch:on"
                    false -> "torch:off"
                    else -> null
                }
            }
            "open_app" -> params["package_name"]?.toString()?.let { "open:$it" }
            "pause_media" -> "pause"
            "set_volume", "volume" -> (params["level"] ?: params["volume"])?.toString()?.toIntOrNull()?.let { "volume:$it" }
            "unlock_device", "unlock" -> "unlock"
            else -> null
        } ?: return RemoteExecutionResult(false, targetDeviceQuery, "This control is unavailable remotely. Use a paired routine.")
        return sendRoutine(context, targetDeviceQuery, listOf(step))
    }
}

class IshaPairedUnlockActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (android.os.Build.VERSION.SDK_INT >= 27) {
            setShowWhenLocked(true)
            setTurnScreenOn(true)
        } else {
            @Suppress("DEPRECATION")
            window.addFlags(android.view.WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or
                android.view.WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON)
        }
        val keyguard = getSystemService(KeyguardManager::class.java)
        keyguard.requestDismissKeyguard(this, object : KeyguardManager.KeyguardDismissCallback() {
            override fun onDismissSucceeded() {
                IshaCrossDeviceBridge.resumeUnlocked(applicationContext)
                finish()
            }
            override fun onDismissCancelled() = finish()
            override fun onDismissError() = finish()
        })
    }
}
