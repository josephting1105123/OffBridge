package com.joseph.clipboard.windows.network

import com.joseph.clipboard.windows.storage.DiagLog
import com.joseph.clipboard.windows.storage.SecurityVault
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.util.Base64
import kotlin.concurrent.thread
import com.joseph.clipboard.windows.network.control.OpenSendCrypto
import com.joseph.clipboard.windows.network.control.SessionCrypto

class FileTransferDaemon(
    private val onOfferReceived: (ip: String, sessionId: String, deviceName: String, manifest: List<Pair<String, Long>>) -> Unit,
    private val onAcceptReceived: (sessionId: String, fgcm: Boolean, useV2: Boolean, socket: Socket) -> Unit,
    private val onResumeReceived: (sessionId: String, fileIndex: Int, offset: Long, ackExpected: Boolean, fgcm: Boolean, useV2: Boolean, seal: Boolean, socket: Socket) -> Unit,
    private val onCancelReceived: (sessionId: String) -> Unit = {},
    /** An Android scanner dialed in for off-grid "send via QR"; the handler owns the socket. */
    private val onP2pHelloReceived: (socket: Socket, header: String) -> Unit = { s, _ -> try { s.close() } catch (_: Exception) {} },
    /** True iff the peer at [ip] advertised [TransferDaemon.OFFER_AUTH_CAP] in discovery. Discovery
     * lives in the separate [TransferDaemon]; the controller wires this to its discovered-node set so
     * the OFFER branch can decide whether to issue the AUTH2 admission challenge. Defaults to "no
     * AUTH2" so a caller that doesn't wire it keeps today's behavior. */
    private val supportsAuth2Provider: (ip: String) -> Boolean = { false },
    /** True iff the peer at [ip] advertised [TransferDaemon.ACCEPT_AUTH_CAP] in discovery — the
     * accept/resume-direction mirror of [supportsAuth2Provider]. Drives whether the ACCEPT_OFFER/
     * RESUME_REQUEST branches challenge the requester before handing the socket off to the streaming
     * callback. Defaults to "no AUTH2R" so a caller that doesn't wire it keeps today's behavior. */
    private val supportsAcceptAuth2Provider: (ip: String) -> Boolean = { false },
    /** True iff [sessionId] names a live OUTGOING off-grid (p2p) session. An off-grid receiver resumes
     * from an ephemeral, never-paired IP, so a matching RESUME_REQUEST is exempt from the LAN trust
     * gate below (XP-05). Exempt is not trusted: the RESUME branch then requires proof of
     * [offGridResumeKey]. Mirrors the Android FileTransferServer exemption. Defaults to "no p2p
     * session" so a caller that doesn't wire it keeps LAN-only behavior. */
    private val isOffGridResumeSession: (sessionId: String) -> Boolean = { false },
    /** The raw ECDH secret from [sessionId]'s P2P_HELLO, which an off-grid resume must prove
     * ([OffGridResumeAuth]) — the sessionId alone travels in the clear in P2P_WELCOME. */
    private val offGridResumeKey: (sessionId: String) -> ByteArray? = { null },
    /** True iff [sessionId] is an active OPEN1 session matching [remoteIp] and the role implied by
     * [header] (outgoing for ACCEPT_OFFER/DECLINE_OFFER, either direction for CANCEL_TRANSFER). */
    private val isOpenSession: (sessionId: String, remoteIp: String, header: String) -> Boolean = { _, _, _ -> false },
    /** True iff [sessionId] is already present in either active-sessions map (OPEN1 step 2d). */
    private val isActiveSessionId: (sessionId: String) -> Boolean = { false },
    /** True iff [sessionId] names any active OPEN1 session (incoming or outgoing), regardless of IP. */
    private val isAnyOpenSession: (sessionId: String) -> Boolean = { false },
    /** Step 4 of OPEN1: atomically registers the incoming session (putIfAbsent) before `OFFER_RECEIVED`
     * is written; returns false if [sessionId] already exists so the daemon closes silently. */
    private val registerOpenOffer: (
        ip: String,
        sessionId: String,
        deviceName: String,
        manifest: List<Pair<String, Long>>,
        sealKey: ByteArray,
        authKey: ByteArray,
        code: String,
    ) -> Boolean = { _, _, _, _, _, _, _ -> false },
    /** Rolls back a session registered by [registerOpenOffer] if writing `OFFER_RECEIVED` throws. */
    private val removeOpenOffer: (sessionId: String) -> Unit = {},
    /** Step 4 of OPEN1: surfaces the registered incoming offer after `OFFER_RECEIVED` is sent and the socket closed. */
    private val showOpenOffer: (sessionId: String) -> Unit = {},
    /** Incoming ACCEPT_OFFER targeting an OPEN1 outgoing session; handler owns [socket]. */
    private val onOpenAcceptReceived: (
        sessionId: String,
        remoteIp: String,
        proofB64: String?,
        socket: Socket,
    ) -> Unit = { _, _, _, s -> try { s.close() } catch (_: Exception) {} },
) {
    private val FILE_TRANSFER_PORT = Ports.FILE_TRANSFER
    private val openRateLock = Any()
    private val openOfferLog = ArrayDeque<Pair<String, Long>>()
    @Volatile private var isRunning = false
    // Written by start(), read/closed by stop() from another thread — @Volatile so stop()
    // observes the bound socket and can actually close it (else the listener can stay bound).
    @Volatile private var serverSocket: ServerSocket? = null
    @Volatile private var listener: Thread? = null

    // Surface the bind result so the controller/UI can tell a live listener from a silently dead one.
    // null = not started / stopped; true = bound & accepting; false = last start() failed to bind.
    private val _isBound = MutableStateFlow<Boolean?>(null)
    val isBound: StateFlow<Boolean?> = _isBound.asStateFlow()
    @Volatile var lastBindError: String? = null
        private set

    /** True while the port is bound and the accept loop is live. */
    val isAlive: Boolean get() = isRunning

    @Synchronized
    fun start() {
        if (isRunning) return

        // Bind on the CALLER's thread so start() returns having already settled isRunning/_isBound —
        // Restart Services can then report the real outcome instead of guessing. The bound socket is
        // still captured into a local for the loop below, so a delayed old thread (after
        // restartServices' stop→delay→start) can never close the NEW socket via the shared field.
        val boundSocket = try {
            ServerSocket().apply {
                reuseAddress = true
                bind(InetSocketAddress(FILE_TRANSFER_PORT))
            }
        } catch (e: Exception) {
            // Bind failed: don't run a dead listener silently — surface it so the UI can show it.
            lastBindError = e.message ?: e.toString()
            _isBound.value = false
            System.err.println("FileTransferDaemon failed to bind port $FILE_TRANSFER_PORT: ${e.message}")
            DiagLog.w("file transfer: bind of TCP $FILE_TRANSFER_PORT failed (${e.message}) — this device cannot receive files until a later start succeeds.")
            return
        }
        serverSocket = boundSocket
        lastBindError = null
        _isBound.value = true
        isRunning = true
        println("FileTransferDaemon started on port $FILE_TRANSFER_PORT")

        listener = thread(isDaemon = true, name = "FileTransfer-Listener") {
            try {
                while (isRunning) {
                    val clientSocket = boundSocket.accept()
                    handleIncomingConnection(clientSocket)
                }
            } catch (e: SocketException) {
                if (isRunning) e.printStackTrace()
            } catch (e: Exception) {
                e.printStackTrace()
            } finally {
                try { boundSocket.close() } catch (_: Exception) {}
                // Only clear the shared field / bound flag if it still points at OUR socket, so a
                // late-exiting old thread can't disturb a freshly restarted listener.
                if (serverSocket === boundSocket) {
                    // Reaching here with isRunning still set means the loop died on its own rather
                    // than via stop() (which nulls the field first, so it never lands in this
                    // branch). Clear the flag or a later start() no-ops at its guard and this device
                    // silently stops receiving files for the rest of the process's life.
                    if (isRunning) {
                        isRunning = false
                        lastBindError = "listener exited unexpectedly"
                        DiagLog.w("file transfer: listener thread exited unexpectedly — this device cannot receive files until the next start")
                        _isBound.value = false
                    } else {
                        _isBound.value = null
                    }
                    serverSocket = null
                }
            }
        }
    }

    @Synchronized
    fun stop() {
        isRunning = false
        try {
            serverSocket?.close()
        } catch (e: Exception) {
            // Ignore
        }
        serverSocket = null
        _isBound.value = null
        // Wait for the accept loop to leave before returning, so a restart's rebind can't race an
        // old listener that still holds the port.
        val leaving = listener
        listener = null
        if (leaving != null) runCatching { leaving.join(WORKER_JOIN_TIMEOUT_MS) }
    }

    private fun handleIncomingConnection(clientSocket: Socket) {
        thread(isDaemon = true, name = "FileTransfer-Handler-${clientSocket.inetAddress.hostAddress}") {
            try {
                // Bound the header read so a peer that connects but never sends a newline
                // can't leak this handler thread forever (only affects reads; the streaming
                // hand-off paths write, so this default is safe and can be overridden later).
                clientSocket.soTimeout = 30000
                val inputStream = clientSocket.getInputStream()
                val header = Net.readLineUtf8(inputStream)
                // Diagnostics: record every inbound control connection so a field log can tell
                // "the phone's OFFER never reached this PC" (firewall/dial) apart from "it reached but
                // was dropped by the admission gate below" (each drop path logs its own reason).
                DiagLog.w("inbound ${clientSocket.inetAddress?.hostAddress}: ${header.take(40)}")

                // Trust gate (parity with Android TransferDaemon.handleIncomingConnection): only
                // paired LAN peers may push files / drive session control. Off-grid P2P_HELLO
                // authenticates itself with the QR token + ECDH HMAC (stronger than IP pairing) and
                // arrives from an ephemeral IP that is never a paired node, so it is exempt. P2P_BUSY
                // is a receiver-side reply Windows already ignores, so it is exempt too.
                //
                // Off-grid resume exemption (XP-05, mirrors Android FileTransferServer): an off-grid
                // receiver whose Wi-Fi dropped mid-transfer reconnects from its ephemeral hotspot IP
                // (never paired) and sends RESUME_REQUEST. If the sessionId names a live outgoing p2p
                // session, let it past this gate; the RESUME branch then makes it prove the session's
                // ECDH secret before any byte flows. LAN resumes are unaffected (their session is
                // transport="lan", so the provider returns false).
                // OPEN1 exemption: OFFER_OPEN is gated by discoverable + rate limit + ECDH commit, and
                // ACCEPT_OFFER / DECLINE_OFFER / CANCEL_TRANSFER are admitted when they match an active
                // OPEN1 session for this remote IP and role.
                val senderIp = clientSocket.inetAddress?.hostAddress
                val isOffGridResume = header.startsWith("RESUME_REQUEST|") &&
                    header.split("|").getOrNull(1)?.let(isOffGridResumeSession) == true
                val isOpenOffer = header.startsWith("OFFER_OPEN|")
                val isOpenControl = senderIp != null &&
                    (header.startsWith("ACCEPT_OFFER|") || header.startsWith("DECLINE_OFFER|") || header.startsWith("CANCEL_TRANSFER|")) &&
                    header.split("|").getOrNull(1)?.let { sid -> isOpenSession(sid, senderIp, header) } == true
                if (!isOffGridResume && !isOpenOffer && !isOpenControl && !header.startsWith("P2P_HELLO|") && !header.startsWith("P2P_BUSY")) {
                    if (senderIp == null || SecurityVault.getAesKey(senderIp) == null) {
                        System.err.println("Blocked transfer header '${header.take(16)}' from $senderIp — not a paired LAN node")
                        DiagLog.w("DROP $senderIp: '${header.take(16)}' — no stored pairing key for this IP (not a paired LAN node). If this is the phone, the PC likely filed the key under a different IP than the phone now sends from.")
                        clientSocket.close()
                        return@thread
                    }
                }

                if (isOpenOffer) {
                    handleOpenOffer(clientSocket, inputStream, header, senderIp)
                } else if (header.startsWith("OFFER|")) {
                    val parts = header.split("|")
                    if (parts.size >= 4) {
                        val sessionId = parts[1]
                        val deviceName = parts[2]
                        val manifestLine = Net.readLineUtf8(inputStream)
                        // Split each entry on the LAST ':' so a name containing ':' is preserved —
                        // byte-for-byte parity with Android (see ManifestCodec / TransferDaemon).
                        val manifest = ManifestCodec.parse(manifestLine).toMutableList()

                        val senderIp = clientSocket.inetAddress?.hostAddress

                        // AUTH2 admission proof: the plain trust gate above only checks that senderIp has
                        // a stored pairing key, so a host spoofing a paired peer's IP (without the key)
                        // could still raise the incoming-file popup. If the sender advertises AUTH2,
                        // require it to PROVE possession of the shared pairing key via an HMAC challenge-
                        // response BEFORE we ack the offer or show the popup. A sender that doesn't
                        // advertise AUTH2 (old build) skips this — byte-identical to before. Mirrors
                        // Android TransferDaemon's OFFER branch exactly (same nonce size, Base64, HMAC).
                        // Anti-downgrade (XP-DEF-01): supportsAuth2 rides the unauthenticated discovery,
                        // so a spoofed advert could strip it and re-open the IP-spoof hole. TOFU: once a
                        // peer proves AUTH2 we pin it, and a later strip is a downgrade — fail closed.
                        // Mirrors Android FileTransferServer (same DowngradePolicy decision + pin).
                        val auth2Decision = if (senderIp != null) DowngradePolicy.decide(
                            peerOffersAead = supportsAuth2Provider(senderIp),
                            pinned = SecurityVault.isAuth2Pinned(senderIp)
                        ) else DowngradePolicy.Decision.PLAINTEXT
                        if (auth2Decision == DowngradePolicy.Decision.BLOCK) {
                            System.err.println("Blocked OFFER from $senderIp — AUTH2 downgrade blocked")
                            DiagLog.w("DROP $senderIp: OFFER — AUTH2 downgrade blocked (peer was pinned AUTH2-capable but this OFFER's discovery advert did not offer it).")
                            clientSocket.close()
                            return@thread
                        }
                        if (auth2Decision == DowngradePolicy.Decision.SEAL && senderIp != null) {
                            val pairingKey = SecurityVault.getAesKey(senderIp)
                            if (pairingKey == null) {
                                // Trust gate said we hold a key for this IP; if it vanished, fail closed.
                                DiagLog.w("DROP $senderIp: OFFER — pairing key vanished between trust gate and AUTH2 challenge.")
                                clientSocket.close()
                                return@thread
                            }
                            val nonce = ByteArray(16).also { java.security.SecureRandom().nextBytes(it) }
                            clientSocket.getOutputStream().write("OFFER_CHALLENGE|${java.util.Base64.getEncoder().encodeToString(nonce)}\n".toByteArray(Charsets.UTF_8))
                            clientSocket.getOutputStream().flush()
                            val proofLine = Net.readLineUtf8(inputStream)
                            val proof = if (proofLine.startsWith("OFFER_PROOF|")) {
                                try { java.util.Base64.getDecoder().decode(proofLine.removePrefix("OFFER_PROOF|")) } catch (_: Exception) { null }
                            } else null
                            val expected = SessionCrypto.hmacSha256(pairingKey, nonce)
                            if (proof == null || !java.security.MessageDigest.isEqual(proof, expected)) {
                                // Missing/malformed/wrong proof ⇒ the sender can't prove it holds the key.
                                // Drop the offer silently: no OFFER_RECEIVED, no popup. (An IP-spoofer
                                // lands here.)
                                System.err.println("Blocked OFFER from $senderIp — AUTH2 proof failed")
                                DiagLog.w("DROP $senderIp: OFFER — AUTH2 proof failed (phone answered the challenge but the HMAC did not match this PC's stored key — key mismatch or wrong IP↔key mapping).")
                                clientSocket.close()
                                return@thread
                            }
                            // Proof valid → pin AUTH2 so a later strip on the discovery is caught above.
                            SecurityVault.pinAuth2(senderIp)
                        }

                        clientSocket.getOutputStream().write("OFFER_RECEIVED\n".toByteArray(Charsets.UTF_8))
                        clientSocket.getOutputStream().flush()

                        onOfferReceived(clientSocket.inetAddress.hostAddress, sessionId, deviceName, manifest)
                    }
                    clientSocket.close()
                } else if (header.startsWith("ACCEPT_OFFER|")) {
                    val parts = header.split("|")
                    val sessionId = parts.getOrNull(1) ?: run { clientSocket.close(); return@thread }
                    if (isAnyOpenSession(sessionId)) {
                        val proofB64 = if (parts.size >= 4 && parts[2] == "open") parts[3] else null
                        onOpenAcceptReceived(sessionId, senderIp ?: "", proofB64, clientSocket)
                    } else {
                        // Receiver appended "fgcm"/"fgcm2" ⇒ it wants the bulk stream FileSeal-sealed;
                        // "fgcm2" additionally selects the v2 AEAD (per-session key + session/file-bound AAD).
                        val acceptFlags = parts.drop(2)
                        val fgcm2 = acceptFlags.contains("fgcm2")
                        val fgcm = acceptFlags.contains("fgcm") || fgcm2
                        if (!performAcceptAuth2Challenge(clientSocket, inputStream)) { clientSocket.close(); return@thread }
                        // Hand off socket to app controller to stream files out
                        onAcceptReceived(sessionId, fgcm, fgcm2, clientSocket)
                    }
                } else if (header.startsWith("RESUME_REQUEST|")) {
                    val parts = header.split("|")
                    if (parts.size >= 4) {
                        val sessionId = parts[1]
                        // OPEN1 sessions do not resume (no stored key); refuse immediately.
                        if (isAnyOpenSession(sessionId)) { clientSocket.close(); return@thread }
                        val fileIndex = parts[2].toIntOrNull() ?: 0
                        val offset = parts[3].toLongOrNull() ?: 0L
                        // Receiver flags after the offset, order-independent: "ack" (COMPLETION_ACK)
                        // and/or "fgcm"/"fgcm2" (FileSeal-sealed bulk stream; "fgcm2" = v2 AEAD).
                        val flags = parts.drop(4)
                        val ackExpected = flags.contains("ack")
                        val fgcm2 = flags.contains("fgcm2")
                        val fgcm = flags.contains("fgcm") || fgcm2
                        // "seal": an off-grid receiver resuming a sealed QR transfer (ECDH key, not
                        // the pairing key — the controller checks it against the session).
                        val seal = flags.contains(OffGridQrSender.ACCEPT_FLAG_SEAL)
                        // AEAD resume restarts the file (GCM records aren't byte-seekable), so the
                        // receiver always sends offset 0 with fgcm/fgcm2. A non-zero offset under AEAD
                        // is malformed — reject it here rather than seal from a wrong chunk index that
                        // only fails later at the receiver's tag check. Mirrors the Android guard.
                        if ((fgcm || seal) && offset != 0L) { clientSocket.close(); return@thread }
                        if (isOffGridResume) {
                            if (!performOffGridResumeChallenge(clientSocket, inputStream, sessionId, flags)) { clientSocket.close(); return@thread }
                        } else if (!performAcceptAuth2Challenge(clientSocket, inputStream)) {
                            clientSocket.close(); return@thread
                        }
                        onResumeReceived(sessionId, fileIndex, offset, ackExpected, fgcm, fgcm2, seal, clientSocket)
                    } else {
                        clientSocket.close()
                    }
                } else if (header.startsWith("CANCEL_TRANSFER|")) {
                    val parts = header.split("|")
                    val sid = parts.getOrNull(1)
                    if (!sid.isNullOrEmpty() && (!isAnyOpenSession(sid) || (senderIp != null && isOpenSession(sid, senderIp, header)))) {
                        onCancelReceived(sid)
                    }
                    clientSocket.close()
                } else if (header.startsWith("DECLINE_OFFER|")) {
                    val parts = header.split("|")
                    val sid = parts.getOrNull(1)
                    if (!sid.isNullOrEmpty() && (!isAnyOpenSession(sid) || (senderIp != null && isOpenSession(sid, senderIp, header)))) {
                        onCancelReceived(sid)
                    }
                    clientSocket.close()
                } else if (header.startsWith("P2P_HELLO|")) {
                    // Off-grid "send via QR": an Android phone scanned our QR and
                    // dialed in. Hand the socket to the controller's QR host, which runs
                    // the handshake and streams the files — it owns the socket lifecycle.
                    onP2pHelloReceived(clientSocket, header)
                } else if (header.startsWith("P2P_BUSY")) {
                    // P2P_BUSY is a receiver-side reply; Windows is the sender, so ignore.
                    clientSocket.close()
                } else {
                    System.err.println("Unknown transfer protocol header: $header")
                    clientSocket.close()
                }
            } catch (e: Exception) {
                e.printStackTrace()
                try { clientSocket.close() } catch (e: Exception) {}
            }
        }
    }

    /**
     * Accept/resume-direction AUTH2R challenge (mirrors the OFFER-direction AUTH2 challenge above,
     * symmetric in the opposite role). The plain trust gate at the top of [handleIncomingConnection]
     * only checks that the sender has a stored pairing key — a host spoofing a paired peer's IP
     * (without the key) could otherwise still receive an outbound file stream by sending
     * ACCEPT_OFFER/RESUME_REQUEST. If the sender advertises [TransferDaemon.ACCEPT_AUTH_CAP], require
     * it to PROVE possession of the shared pairing key via an HMAC challenge-response BEFORE the
     * socket is handed off to [onAcceptReceived]/[onResumeReceived]. A peer that doesn't advertise it
     * (old build, or a legacy pin) skips this — byte-identical to before. TOFU-pinned via
     * [SecurityVault.pinAuth2Accept] so a later capability-strip is a downgrade, not a silent skip.
     *
     * [inputStream] must be the SAME stream [handleIncomingConnection] has already read the header
     * from, so the proof-line read continues from exactly where header parsing left off. Returns
     * false ⇒ caller must close the socket and stop; no callback, no bytes.
     */
    /**
     * Off-grid RESUME_REQUEST admission (mirrors Android FileTransferServer): the receiver must prove
     * the ECDH secret from this session's P2P_HELLO. A receiver that didn't send
     * [OffGridResumeAuth.FLAG] is too old to answer, so it is refused rather than sent a challenge
     * line it would write into its .part file.
     */
    private fun performOffGridResumeChallenge(clientSocket: Socket, inputStream: java.io.InputStream, sessionId: String, flags: List<String>): Boolean {
        val ip = clientSocket.inetAddress?.hostAddress
        val key = offGridResumeKey(sessionId)
        if (key == null) {
            DiagLog.w("DROP $ip: off-grid RESUME for $sessionId — session holds no handshake key.")
            return false
        }
        if (OffGridResumeAuth.FLAG !in flags) {
            DiagLog.w("DROP $ip: off-grid RESUME for $sessionId — the phone can't prove the session key (update it, or re-scan the QR).")
            return false
        }
        val ok = try {
            OffGridResumeAuth.challenge(inputStream, clientSocket.getOutputStream(), key, sessionId)
        } catch (_: Exception) { false }
        if (!ok) DiagLog.w("DROP $ip: off-grid RESUME for $sessionId — resume proof failed.")
        return ok
    }

    private fun performAcceptAuth2Challenge(clientSocket: Socket, inputStream: java.io.InputStream): Boolean {
        val senderIp = clientSocket.inetAddress?.hostAddress ?: return false
        val decision = DowngradePolicy.decide(
            peerOffersAead = supportsAcceptAuth2Provider(senderIp),
            pinned = SecurityVault.isAuth2AcceptPinned(senderIp)
        )
        if (decision == DowngradePolicy.Decision.BLOCK) {
            System.err.println("Blocked ACCEPT/RESUME from $senderIp — AUTH2R downgrade blocked")
            DiagLog.w("DROP $senderIp: ACCEPT/RESUME — AUTH2R downgrade blocked (peer was pinned AUTH2R-capable but this request's discovery advert did not offer it).")
            return false
        }
        if (decision == DowngradePolicy.Decision.SEAL) {
            val pairingKey = SecurityVault.getAesKey(senderIp)
            if (pairingKey == null) {
                DiagLog.w("DROP $senderIp: ACCEPT/RESUME — pairing key vanished between trust gate and AUTH2R challenge.")
                return false
            }
            val nonce = ByteArray(16).also { java.security.SecureRandom().nextBytes(it) }
            clientSocket.getOutputStream().write("ACCEPT_CHALLENGE|${java.util.Base64.getEncoder().encodeToString(nonce)}\n".toByteArray(Charsets.UTF_8))
            clientSocket.getOutputStream().flush()
            val proofLine = Net.readLineUtf8(inputStream)
            val proof = if (proofLine.startsWith("ACCEPT_PROOF|")) {
                try { java.util.Base64.getDecoder().decode(proofLine.removePrefix("ACCEPT_PROOF|")) } catch (_: Exception) { null }
            } else null
            val expected = SessionCrypto.hmacSha256(pairingKey, nonce)
            if (proof == null || !java.security.MessageDigest.isEqual(proof, expected)) {
                System.err.println("Blocked ACCEPT/RESUME from $senderIp — AUTH2R proof failed")
                DiagLog.w("DROP $senderIp: ACCEPT/RESUME — AUTH2R proof failed (peer answered the challenge but the HMAC did not match this device's stored key).")
                return false
            }
            SecurityVault.pinAuth2Accept(senderIp)
        }
        // DowngradePolicy.Decision.PLAINTEXT → legacy peer that never advertised AUTH2R (this also
        // covers off-grid p2p requesters, which never appear in LAN discovery at all): skip the
        // challenge, exactly as before.
        return true
    }

    private fun allowOpenOffer(senderIp: String, nowMs: Long = System.currentTimeMillis()): Boolean =
        synchronized(openRateLock) {
            val cutoff = nowMs - OPEN_RATE_WINDOW_MS
            while (openOfferLog.isNotEmpty() && openOfferLog.first().second < cutoff) {
                openOfferLog.removeFirst()
            }
            if (openOfferLog.size >= OPEN_RATE_MAX_TOTAL) return false
            if (openOfferLog.count { it.first == senderIp } >= OPEN_RATE_MAX_PER_IP) return false
            openOfferLog.addLast(senderIp to nowMs)
            true
        }

    /**
     * OPEN1 Connection 1 receiver handshake (steps 2a–2d and 4 of the shared protocol spec).
     * Any check failure closes the socket silently with no reply and no popup.
     */
    private fun handleOpenOffer(
        clientSocket: Socket,
        inputStream: java.io.InputStream,
        header: String,
        senderIp: String?,
    ) {
        try {
            if (senderIp.isNullOrEmpty()) {
                clientSocket.close()
                return
            }
            // Step 2a: exact 5-part header, fileCount >= 1, 32-byte SHA-256 commit.
            val parts = header.split("|")
            if (parts.size != 5) {
                clientSocket.close()
                return
            }
            val sessionId = parts[1]
            val senderName = parts[2]
            val fileCount = parts[3].toIntOrNull()
            val commit = try { Base64.getDecoder().decode(parts[4]) } catch (_: Exception) { null }
            if (sessionId.isEmpty() || fileCount == null || fileCount < 1 || commit == null || commit.size != 32) {
                clientSocket.close()
                return
            }
            // Step 2b: device must be discoverable.
            if (!SecurityVault.isDiscoverable()) {
                clientSocket.close()
                return
            }
            // Step 2c: rolling 10-minute rate limit (3 per IP, 10 total), counted after 2a–2b pass.
            if (!allowOpenOffer(senderIp)) {
                DiagLog.w("DROP $senderIp: OFFER_OPEN rate-limited")
                clientSocket.close()
                return
            }
            // Step 2d: sessionId must not already exist in active sessions.
            if (isActiveSessionId(sessionId)) {
                clientSocket.close()
                return
            }

            clientSocket.soTimeout = 10000
            val manifestLine = Net.readLineUtf8(inputStream)
            val manifest = ManifestCodec.parse(manifestLine)
            if (manifest.isEmpty() || manifest.any { it.second < 0L } || manifest.size != fileCount) {
                clientSocket.close()
                return
            }

            val kp = OpenSendCrypto.newKeyPair()
            val myPub = OpenSendCrypto.encodePub(kp.public)
            val out = clientSocket.getOutputStream()
            out.write("OPEN_KEY|${Base64.getEncoder().encodeToString(myPub)}\n".toByteArray(Charsets.UTF_8))
            out.flush()

            // Step 4: read OPEN_REVEAL (10 s timeout), verify SHA-256(senderPub) == commit and SPKI key.
            val revealLine = Net.readLineUtf8(inputStream)
            if (!revealLine.startsWith("OPEN_REVEAL|")) {
                clientSocket.close()
                return
            }
            val senderPubBytes = try {
                Base64.getDecoder().decode(revealLine.removePrefix("OPEN_REVEAL|"))
            } catch (_: Exception) {
                null
            }
            if (senderPubBytes == null || !OpenSendCrypto.verify(commit, OpenSendCrypto.commit(senderPubBytes))) {
                clientSocket.close()
                return
            }
            val senderPub = OpenSendCrypto.decodePub(senderPubBytes)
            if (senderPub == null) {
                clientSocket.close()
                return
            }

            val keys = OpenSendCrypto.derive(
                myPriv = kp.private,
                peerPub = senderPub,
                sessionId = sessionId,
                senderPub = senderPubBytes,
                receiverPub = myPub,
            )
            if (!registerOpenOffer(senderIp, sessionId, senderName, manifest, keys.sealKey, keys.authKey, keys.code)) {
                clientSocket.close()
                return
            }
            try {
                out.write("OFFER_RECEIVED\n".toByteArray(Charsets.UTF_8))
                out.flush()
            } catch (e: Exception) {
                removeOpenOffer(sessionId)
                throw e
            }
            try { clientSocket.close() } catch (_: Exception) {}
            showOpenOffer(sessionId)
        } catch (e: Exception) {
            DiagLog.w("OPEN offer from $senderIp failed: ${e.message ?: e.javaClass.simpleName}")
            try { clientSocket.close() } catch (_: Exception) {}
        }
    }

    companion object {
        private const val OPEN_RATE_WINDOW_MS = 10L * 60L * 1000L
        private const val OPEN_RATE_MAX_PER_IP = 3
        private const val OPEN_RATE_MAX_TOTAL = 10
    }
}
