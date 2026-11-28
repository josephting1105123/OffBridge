package com.EntropicSoftwareLab.ClipboardShare

import android.content.Context
import com.EntropicSoftwareLab.ClipboardShare.transport.TransportConnection
import com.EntropicSoftwareLab.ClipboardShare.transport.SocketConnection
import com.EntropicSoftwareLab.ClipboardShare.transport.SessionCrypto
import com.EntropicSoftwareLab.ClipboardShare.transport.OffGridResumeAuth
import com.EntropicSoftwareLab.ClipboardShare.transport.OffGridHandshake
import com.EntropicSoftwareLab.ClipboardShare.transport.OpenSendCrypto
import com.EntropicSoftwareLab.ClipboardShare.transport.TransportDiag
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import java.io.InputStream
import com.EntropicSoftwareLab.ClipboardShare.transport.FileSeal
import java.net.Socket
import java.net.InetSocketAddress
import android.net.Uri
import android.widget.Toast
import androidx.documentfile.provider.DocumentFile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Semaphore




object DownloadEngine {
    fun executeDownloadStream(context: Context, socket: Socket, session: TransferSession, fileKey: ByteArray? = null) {
        executeDownloadStream(context, SocketConnection(socket), session, fileKey)
    }

    /**
     * Accept/resume-direction AUTH2R challenge, requester side (mirrors
     * FileTransferServer.performAcceptAuth2Challenge, the responder side). ALWAYS speculatively
     * peeks up to one short line off [connection]'s input for an ACCEPT_CHALLENGE and, if present,
     * answers it with an HMAC proof of the shared pairing key — proving to the sender that WE hold
     * the key before it starts streaming bytes to us.
     *
     * Deliberately unconditional (no discovery-capability gate): the sender's decision to challenge
     * is driven by ITS OWN belief about US (does IT see us as AUTH2R-capable), which is a DIFFERENT
     * fact from whether WE believe the sender supports AUTH2R — the two beliefs are independently
     * derived from passively-received, lossy UDP discovery caches and can disagree, especially right
     * after a network blip (exactly when auto-resume fires). An earlier version gated this peek on
     * our own belief about the sender; when that belief was stale/false while the sender's belief
     * about US was fresh/true, the sender sent a real challenge that this function never looked for,
     * and the raw "ACCEPT_CHALLENGE|..." bytes got fed to executeDownloadStream as if they were file
     * content — corrupting the start of the file. Peeking unconditionally costs one bounded,
     * non-blocking-beyond-soTimeout buffer scan (a few method calls, not a network round trip) and
     * removes the race entirely: the requester no longer needs to correctly guess anything.
     *
     * Safety: [connection] must be a [SocketConnection] (its `input` is a cached
     * [java.io.PushbackInputStream] — see that class). If the sender decided NOT to challenge this
     * time (e.g. its own DowngradePolicy computed PLAINTEXT, or it's an old build that never
     * understood [TransferDaemon.ACCEPT_AUTH_CAP] at all), whatever this read consumed is losslessly
     * pushed back onto that same stream — executeDownloadStream then reads the file's original,
     * untouched bytes from the top. This holds regardless of capability beliefs on either side.
     *
     * The probe matches [ACCEPT_CHALLENGE_PREFIX] one byte at a time and gives up at the FIRST
     * differing byte, rather than reading ahead to a newline. That distinction is load-bearing, not
     * a micro-optimisation: a newline-seeking probe has to keep reading until the file's own bytes
     * happen to contain a 0x0A, so against a non-challenging sender (every already-shipped
     * 3.7.1/3.7.4 peer) a transfer whose ENTIRE byte stream is shorter than the scan bound and
     * contains no newline — a short no-trailing-newline note, a tiny binary, a small sealed file
     * whose ciphertext happens to lack 0x0A — would block until the socket's own soTimeout and fail
     * the transfer outright. Matching the prefix instead reads exactly one byte in the overwhelming
     * common case (a file almost never starts with 'A'), and at most [ACCEPT_CHALLENGE_PREFIX].size.
     */
    private fun answerAcceptChallengeIfExpected(context: Context, connection: TransportConnection, targetIp: String) {
        val pushback = connection.input as? java.io.PushbackInputStream ?: return
        val consumed = java.io.ByteArrayOutputStream()
        var isChallenge = true
        try {
            for (expected in ACCEPT_CHALLENGE_PREFIX) {
                val b = pushback.read()
                if (b == -1) { isChallenge = false; break }
                consumed.write(b)
                if (b.toByte() != expected) { isChallenge = false; break }
            }
        } catch (e: java.net.SocketTimeoutException) {
            // The peer sent nothing at all within the socket timeout. Either a zero-byte payload
            // from a non-challenging sender, or a link that just died — both are the stream path's
            // problem to report, not this probe's. Restore and hand over. A read timeout leaves the
            // socket usable, and the timed-out read itself consumed nothing.
            isChallenge = false
        }
        if (!isChallenge) {
            // Not a challenge — restore every byte this probe consumed, in original order, so
            // executeDownloadStream reads the file's exact original bytes from the top.
            val bytes = consumed.toByteArray()
            if (bytes.isNotEmpty()) pushback.unread(bytes)
            return
        }
        // The full prefix matched, so a challenge really is in flight and the rest of the line is
        // owed to us — read it to the newline and fail the transfer if it never arrives, rather than
        // restoring a half-consumed challenge into the file stream.
        val nonceB64 = java.io.ByteArrayOutputStream()
        while (nonceB64.size() < ACCEPT_NONCE_MAX_B64_BYTES) {
            val b = pushback.read()
            if (b == -1 || b == '\n'.code) break
            nonceB64.write(b)
        }
        val nonce = try {
            android.util.Base64.decode(nonceB64.toString("UTF-8"), android.util.Base64.NO_WRAP)
        } catch (e: Exception) {
            throw Exception("Malformed ACCEPT_CHALLENGE from $targetIp")
        }
        val pairingKey = SecurityVault.getKeyForNode(context, targetIp)
            ?: throw Exception("No pairing key to answer ACCEPT_CHALLENGE for $targetIp")
        val proof = SessionCrypto.hmacSha256(pairingKey, nonce)
        connection.output.write("ACCEPT_PROOF|${android.util.Base64.encodeToString(proof, android.util.Base64.NO_WRAP)}\n".toByteArray(Charsets.UTF_8))
        connection.output.flush()
        SecurityVault.pinAuth2Accept(context, targetIp)
    }

    /** Wire constant: the exact bytes an AUTH2R challenge line opens with. Matched byte-by-byte by
     *  [answerAcceptChallengeIfExpected], so it must stay identical to the Windows client's
     *  FileTransferDaemon/ClipboardAppController spelling — see Auth2VectorTest, which pins it. */
    private val ACCEPT_CHALLENGE_PREFIX = "ACCEPT_CHALLENGE|".toByteArray(Charsets.UTF_8)

    /** Bound on the base64 nonce following the prefix (16 raw bytes ⇒ 24 chars). Generous, but
     *  bounded so a peer that sends a matching prefix and then streams forever can't grow the
     *  buffer without limit. */
    private const val ACCEPT_NONCE_MAX_B64_BYTES = 128

    /**
     * V4 §2: the carrier-neutral download path — protocol bytes don't depend on the carrier.
     * A non-null [fileKey] (the shared pairing key) means the bulk stream is FileSeal-sealed and is
     * decrypted here; null keeps the legacy plaintext read (off-grid + legacy peers).
     */
    fun executeDownloadStream(context: Context, connection: TransportConnection, session: TransferSession, fileKey: ByteArray? = null) {
        val manifest = session.manifest

        TransferDaemon.daemonScope.launch(Dispatchers.IO) {
            // Destination snapshot: read the "Save file/media to" prefs once per session (first
            // stream) and pin them on the session, so every later pass — append after a drop, the
            // resume-offset probe — writes and probes the SAME destination even when the user flips
            // a save setting mid-transfer. Re-reading live here split the .part across two folders
            // and silently corrupted the resumed file (FOLLOWUPS-2026-07-06 #1).
            if (!session.destResolved) {
                synchronized(session) {
                    if (!session.destResolved) {
                        val prefs = context.getSharedPreferences(FILE_BRIDGE_PREFS, Context.MODE_PRIVATE)
                        session.destSaveTreeUri = prefs.getString("save_location_uri", null)
                        // "Save media to": GALLERY (default) publishes photos/videos into the
                        // Pictures|Movies gallery collections; SAME_AS_FILES keeps them in the
                        // file save folder like everything else.
                        session.destSaveMediaTo = prefs.getString("save_media_to", TransferUtils.SAVE_MEDIA_GALLERY)
                            ?: TransferUtils.SAVE_MEDIA_GALLERY
                        session.destResolved = true
                    }
                }
            }
            val saveLocationUriString = session.destSaveTreeUri
            val saveDir = if (saveLocationUriString != null) {
                DocumentFile.fromTreeUri(context, Uri.parse(saveLocationUriString))
            } else {
                null
            }
            val saveMediaTo = session.destSaveMediaTo
            val stagingDir = TransferUtils.receiveStagingDir(context)
            // One listing of the custom SAF folder per stream pass — a provider children-query
            // is expensive and findFile() is a full scan per call. It seeds the session-start
            // name reservation AND backs every promote-time collision check below, gaining each
            // promoted name as the batch progresses. A received file must never claim (or be
            // renamed over) a name already in that folder: the old delete-then-rename promote
            // was a confirmed unprompted data-loss path (FOLLOWUPS-2026-07-06 #4).
            val safTreeNames: HashSet<String> = if (saveDir != null) {
                try { saveDir.listFiles().mapNotNullTo(HashSet()) { it.name } } catch (_: Exception) { HashSet() }
            } else HashSet()

            try {
                connection.setReadTimeout(10000) // 10 second network timeout
                val inputStream = connection.input
                val buffer = ByteArray(TRANSFER_BUFFER_SIZE)
                // v2 (session.fileV2Negotiated, set when we sent "fgcm2") uses the per-session key and
                // the session/file-bound AAD prefix; v1 keeps deriveKey + empty prefix. Must mirror the
                // sender's streamSessionFiles derivation exactly or the AEAD tag fails.
                val aeadKeySpec = fileKey?.let {
                    FileSeal.keySpec(if (session.fileV2Negotiated) FileSeal.deriveKeyV2(it, session.sessionId) else FileSeal.deriveKey(it))
                }

                if (session.localFileNames.isEmpty()) {
                    // Reserve leaf names against (a) THIS batch — two manifest entries flattening to
                    // the same leaf must not overwrite each other — and (b) what is ALREADY at each
                    // destination. The destinations (staging dir + both media publish collections) are
                    // listed ONCE into sets: per-candidate File.exists() probes cost O(N) stats for a
                    // folder batch, and — the real bug — a probe of the FINAL name can't see another
                    // live session's in-flight "name.part" sidecar, so two concurrent same-name
                    // receives streamed into ONE shared sidecar and corrupted both. A listing surfaces
                    // the sidecars and dedupeName(reservePartSidecars) treats "name.part" as claiming
                    // "name". SAF-bound entries additionally reserve against the custom folder's
                    // listing (safTreeNames, which includes its .part names).
                    val reservedNonSaf = HashSet<String>()
                    try { stagingDir.list()?.let { reservedNonSaf.addAll(it) } } catch (_: Exception) {}
                    for (cat in arrayOf(TransferUtils.MediaCategory.IMAGE, TransferUtils.MediaCategory.VIDEO)) {
                        // Current album AND the pre-rename one: a name still held by a file
                        // MediaFolderMigration couldn't move must stay claimed, or history "open"
                        // would resolve the older record to the newly received file instead.
                        for (dir in TransferUtils.publicMediaDirs(cat)) {
                            try { dir.list()?.let { reservedNonSaf.addAll(it) } } catch (_: Exception) {}
                        }
                    }
                    // Also reserve the names other LIVE incoming sessions have already claimed: their
                    // sidecar may not exist on disk yet (they name at stream start, write later), so
                    // the listing alone can miss a same-instant race. The other session's plain
                    // ArrayList may be mid-grow on another core, so a torn read CAN throw — best-effort
                    // catch and fall back to the on-disk listing, like the sibling reads above.
                    for (other in TransferDaemon.activeSessions.values) {
                        if (other === session || !other.isIncoming) continue
                        try {
                            for (idx in 0 until other.localFileNames.size) {
                                other.localFileNames.getOrNull(idx)?.let { reservedNonSaf.add(it) }
                            }
                        } catch (_: Exception) {}
                    }
                    val reservedSaf = HashSet(safTreeNames).apply { addAll(reservedNonSaf) }
                    for (m in manifest) {
                        // Sanitize the manifest-supplied name before it ever hits the filesystem
                        // (path-traversal / reserved chars), matching the Windows receiver (XP-DEF-03).
                        var finalName = TransferUtils.sanitizeIncomingFileName(m.first)
                        if (session.currentOffset == 0L) {
                            val landsInSafTree = saveDir != null && !TransferUtils.routeMediaToGallery(finalName, saveMediaTo)
                            finalName = TransferUtils.dedupeName(
                                emptyList(), finalName,
                                if (landsInSafTree) reservedSaf else reservedNonSaf,
                                reservePartSidecars = true
                            )
                        }
                        reservedNonSaf.add(finalName)
                        reservedSaf.add(finalName)
                        session.localFileNames.add(finalName)
                    }
                    TransferHistoryManager.updateFileNames(context, session.sessionId, session.localFileNames)
                }

                for (i in session.currentFileIndex until manifest.size) {
                    val (fname, fsize) = manifest[i]
                    val isFolder = fname.endsWith("/")
                    
                    if (isFolder) continue

                    // Name list and manifest can drift (e.g. resumed session); guard the
                    // index so a mismatch skips the entry instead of throwing IndexOutOfBounds.
                    val finalName = session.localFileNames.getOrNull(i) ?: continue

                    // Stream into a ".part" sidecar; promote it to the real name only once every byte
                    // is on disk, so a mid-transfer drop leaves a .part instead of a truncated real file.
                    val partName = "$finalName.part"
                    val append = session.currentOffset > 0
                    // Media under "Save media to: Gallery" is staged in Download and then published into
                    // Pictures|Movies/"OffBridge" — even when a custom file folder is set, so it
                    // bypasses the SAF folder. Everything else (all files, plus media under "Same as
                    // files") goes to the file folder: the SAF tree if chosen, otherwise Download.
                    val routeToGallery = TransferUtils.routeMediaToGallery(finalName, saveMediaTo)
                    val saveTree = if (routeToGallery) null else saveDir
                    var partDoc: DocumentFile? = null
                    var partFile: java.io.File? = null
                    val outputStream = if (saveTree != null && saveTree.canWrite()) {
                        val doc = saveTree.findFile(partName) ?: saveTree.createFile("*/*", partName)
                        partDoc = doc
                        if (doc != null) {
                            context.contentResolver.openOutputStream(doc.uri, if (append) "wa" else "w")
                        } else null
                    } else {
                        // Public Download on API 30+; app-private staging on API 29, where a raw
                        // write into a public collection throws EACCES (scoped storage, no legacy
                        // flag) and used to stall the session unrecoverably (FOLLOWUPS-2026-07-06
                        // #3). API-29 files are published out via MediaStore after promote.
                        val pf = java.io.File(stagingDir, partName)
                        partFile = pf
                        java.io.FileOutputStream(pf, append)
                    }
                    
                    // A null stream (SAF createFile failed, permission lost) must abort. The old
                    // `outputStream?.use{}` silently skipped writing this file's bytes while still
                    // advancing currentFileIndex/currentOffset, so the receiver kept reading this
                    // file's promised bytes out of the NEXT file — corrupting the rest of the batch.
                    if (outputStream == null) throw java.io.IOException("Cannot open output for $finalName")
                    outputStream.use { out ->
                        if (aeadKeySpec != null) {
                            // AEAD: read GCM records, decrypt, and append plaintext until we have the
                            // file's plaintext bytes. AEAD resume restarts the file (currentOffset==0).
                            var remaining = fsize - session.currentOffset
                            var chunkIndex = session.currentOffset / FileSeal.CHUNK_SIZE
                            // Same 0-based manifest index [i] the sender binds into the v2 AAD prefix.
                            val aadPrefix = if (session.fileV2Negotiated) FileSeal.v2AadPrefix(session.sessionId, i.toLong()) else ByteArray(0)
                            while (remaining > 0) {
                                if (session.isCancelled) throw Exception("Transfer cancelled")
                                val pt = FileSeal.openChunk(aeadKeySpec, inputStream, chunkIndex, remaining, aadPrefix)
                                out.write(pt)
                                session.currentOffset += pt.size
                                remaining -= pt.size
                                chunkIndex++
                            }
                        } else {
                            var remainingBytes = fsize - session.currentOffset
                            while (remainingBytes > 0) {
                                val toRead = if (remainingBytes > buffer.size) buffer.size else remainingBytes.toInt()
                                val read = inputStream.read(buffer, 0, toRead)
                                if (read == -1) throw java.io.IOException("Stream closed unexpectedly")
                                out.write(buffer, 0, read)
                                session.currentOffset += read
                                remainingBytes -= read
                            }
                        }
                    }

                    // Promote the completed .part to its final name — NEVER by deleting a same-name
                    // file that appeared since the session-start dedupe. That file is either the
                    // user's own document (the old delete-then-rename was a confirmed unprompted
                    // data-loss path, FOLLOWUPS-2026-07-06 #4) or our own already-promoted copy
                    // after a lost completion-ack re-drove the resume. Promote under a fresh
                    // "name (N)" instead; an empty re-drive sidecar is just dropped.
                    partDoc?.let { doc ->
                        if (finalName in safTreeNames && doc.length() == 0L && fsize > 0L) {
                            // Re-driven resume after this file was already promoted: nothing was
                            // appended and the finished file is in place — drop the empty sidecar.
                            // fsize > 0 keeps a genuinely empty manifest file (also 0-length on
                            // disk) from being mistaken for a re-drive and silently discarded.
                            doc.delete()
                        } else {
                            val promoteName = promoteAndRoute(
                                context,
                                PartSource.SafDoc(doc, safTreeNames) { promoted ->
                                    if (promoted != finalName) recordLocalName(context, session, i, promoted)
                                },
                                finalName,
                            )
                            if (promoteName == null) {
                                // Exhausted the rename attempts: the bytes stay in the .part. Log so a
                                // "received but missing" report is diagnosable rather than silent.
                                TransportDiag.log("RX: promote failed for $finalName — left as .part")
                            }
                        }
                    }
                    partFile?.let { pf ->
                        val parentDir = pf.parentFile
                        val existsAlready = java.io.File(parentDir, finalName).exists()
                        if (existsAlready && pf.length() == 0L && fsize > 0L) {
                            // Re-driven resume after this file was already promoted: nothing was
                            // appended and the finished file is in place — drop the empty sidecar.
                            // fsize > 0 keeps a genuinely empty manifest file (also 0-length on
                            // disk) from being mistaken for a re-drive and silently discarded.
                            pf.delete()
                        } else {
                            val promoteName = promoteAndRoute(
                                context,
                                PartSource.StagedFile(
                                    file = pf,
                                    routeToGallery = routeToGallery,
                                    onPromoted = { promoted ->
                                        if (promoted != finalName) recordLocalName(context, session, i, promoted)
                                    },
                                    publishFn = { finalFile, publish ->
                                        publishPromotedFileAsync(context, session, i, finalFile, publish)
                                    },
                                ),
                                finalName,
                            )
                            if (promoteName == null) {
                                // Exhausted the rename attempts: the bytes stay in the .part. Log so a
                                // "received but missing" report is diagnosable rather than silent.
                                TransportDiag.log("RX: promote failed for $finalName — left as .part")
                            }
                        }
                    }
                    session.currentFileIndex = i + 1
                    session.currentOffset = 0
                }

                // End-to-end delivery confirmation: tell the sender every byte is on disk so it
                // declares "completed" on delivery, not on its own TCP write. Best-effort — an old
                // sender (no COMPLETION_ACK cap) never set this flag and isn't waiting for it.
                // Gate "completed" on the delivery ack actually reaching the sender. If the ack write
                // fails, the sender still sees the transfer as incomplete and will resume — so mark it
                // paused here too (keeping the session) rather than falsely declaring it completed.
                val ackDelivered = if (session.completionAckRequired) {
                    try {
                        connection.output.write("TRANSFER_COMPLETE|${session.sessionId}\n".toByteArray(Charsets.UTF_8))
                        connection.output.flush()
                        true
                    } catch (_: Exception) { false }
                } else true

                if (ackDelivered) {
                    TransferDaemon.removeActiveSession(session.sessionId)
                    TransferHistoryManager.updateStatus(context, session.sessionId, "completed", manifest.size)
                } else {
                    session.isPaused = true
                    session.lastUpdated = System.currentTimeMillis()
                    TransferHistoryManager.updateStatus(context, session.sessionId, "paused", session.currentFileIndex, session.currentOffset)
                }

            } catch (e: Exception) {
                if (e is CancellationException) throw e
                e.printStackTrace()
                if (session.isCancelled) {
                    TransferHistoryManager.updateStatus(context, session.sessionId, "cancelled", session.currentFileIndex, session.currentOffset)
                } else if (session.openAuthKey != null) {
                    session.isCancelled = true
                    TransferDaemon.removeActiveSession(session.sessionId)
                    TransferHistoryManager.updateStatus(context, session.sessionId, "cancelled", session.currentFileIndex, session.currentOffset)
                } else {
                    session.isPaused = true
                    session.lastUpdated = System.currentTimeMillis()
                    TransferHistoryManager.updateStatus(context, session.sessionId, "paused", session.currentFileIndex, session.currentOffset)
                    // Transient drop while the L2 route persists → re-dial automatically (bounded +
                    // backed off). A genuinely dead route makes every attempt fail with no progress
                    // and the session is left paused for a manual resume after the budget runs out.
                    TransferDaemon.scheduleAutoResume(context, session)
                }
            } finally {
                try { connection.close() } catch(e:Exception){}
                // If the receiver backgrounded this download (left the camera), release the Wi-Fi
                // Direct joiner it held now that the download reached a terminal state. No-op when the
                // screen is still resident (never handed off).
                com.EntropicSoftwareLab.ClipboardShare.offgrid.OffGridLiveTransfer.finishIfArmed(session.sessionId)
            }
        }
    }

    /** Updates the session's local leaf-name list and the persisted history together, so the
     *  history "open" action always points at the file that is actually on disk. */
    private fun recordLocalName(context: Context, session: TransferSession, index: Int, name: String) {
        session.localFileNames[index] = name
        TransferHistoryManager.updateFileNames(context, session.sessionId, session.localFileNames)
    }

    /**
     * Source of a completed ".part" sidecar ready to be promoted to its final destination.
     * [SafDoc] and [StagedFile] back the LAN/off-grid receive loop (whose sidecar already sits in
     * the resolved destination); [ExternalPartFile] backs callers such as Quick Share that stage into
     * an app-private cache `.part` and resolve `save_location_uri` / `save_media_to` on commit.
     */
    internal sealed class PartSource {
        class SafDoc(
            val doc: DocumentFile,
            val safTreeNames: MutableSet<String>,
            val onPromoted: (String) -> Unit = {},
        ) : PartSource()

        class StagedFile(
            val file: java.io.File,
            val routeToGallery: Boolean,
            val onPromoted: (String) -> Unit = {},
            val publishFn: ((java.io.File, (Context, java.io.File) -> String?) -> Unit)? = null,
        ) : PartSource()

        class ExternalPartFile(val file: java.io.File) : PartSource()
    }

    /** Convenience overload for callers holding an app-private `.part` [java.io.File]. */
    internal fun promoteAndRoute(context: Context, partSource: java.io.File, finalName: String): String? =
        promoteAndRoute(context, PartSource.ExternalPartFile(partSource), finalName)

    /**
     * Promotes a completed `.part` sidecar to [finalName] (or a deduped `"name (N)"` on collision —
     * never overwriting an existing file) and routes it to the user's configured destination
     * (custom SAF folder, gallery Pictures/Movies collection, or Downloads). Returns the promoted
     * leaf name, or null if promotion failed.
     */
    internal fun promoteAndRoute(context: Context, partSource: PartSource, finalName: String): String? {
        return when (partSource) {
            is PartSource.SafDoc -> {
                val doc = partSource.doc
                val safTreeNames = partSource.safTreeNames
                var promoteName = if (finalName in safTreeNames)
                    TransferUtils.dedupeName(emptyList(), finalName, safTreeNames) else finalName
                // renameTo can fail on a collision the stream-start listing can't see
                // (a file created in the folder since then) — advance to the next
                // "name (N)" rather than silently stranding fully received bytes in
                // the .part with the session still reported completed.
                var renamed = false
                for (attempt in 0 until 4) {
                    if (doc.renameTo(promoteName)) { renamed = true; break }
                    safTreeNames.add(promoteName)
                    promoteName = TransferUtils.dedupeName(emptyList(), finalName, safTreeNames)
                }
                if (renamed) {
                    safTreeNames.add(promoteName)
                    partSource.onPromoted(promoteName)
                    promoteName
                } else {
                    null
                }
            }

            is PartSource.StagedFile -> {
                val pf = partSource.file
                val parentDir = pf.parentFile
                val existsAlready = java.io.File(parentDir, finalName).exists()
                var promoteName = if (existsAlready)
                    TransferUtils.dedupeName(listOfNotNull(parentDir), finalName) else finalName
                var finalFile = java.io.File(parentDir, promoteName)
                // renameTo can fail on a same-name file exists() can't see (on API 30+
                // public Download, other apps' files are invisible to java.io probes but
                // FUSE refuses to replace them) — advance to the next "name (N)" rather
                // than silently stranding the received bytes in the .part.
                var renamed = false
                val tried = HashSet<String>()
                for (attempt in 0 until 4) {
                    if (pf.renameTo(finalFile)) { renamed = true; break }
                    tried.add(promoteName)
                    promoteName = TransferUtils.dedupeName(listOfNotNull(parentDir), finalName, tried)
                    finalFile = java.io.File(parentDir, promoteName)
                }
                if (!renamed) return null
                partSource.onPromoted(promoteName)
                val publishFn = partSource.publishFn
                when {
                    partSource.routeToGallery -> {
                        // Images/videos move on into Pictures|Movies/"OffBridge" so
                        // gallery apps actually list them (scanning them inside Download
                        // never surfaces them in a gallery's photo view).
                        if (publishFn != null) {
                            publishFn(finalFile, TransferUtils::publishReceivedMedia)
                            promoteName
                        } else {
                            TransferUtils.publishReceivedMedia(context, finalFile) ?: promoteName
                        }
                    }
                    TransferUtils.isLegacyScopedStorage() -> {
                        // API 29 staged this file app-privately (raw public-Download writes
                        // EACCES there) — copy it out to the public Downloads collection via
                        // MediaStore so the user can actually see it.
                        if (publishFn != null) {
                            publishFn(finalFile, TransferUtils::publishToPublicDownloads)
                            promoteName
                        } else {
                            TransferUtils.publishToPublicDownloads(context, finalFile) ?: promoteName
                        }
                    }
                    else -> {
                        // Stays in Download — a non-media file, or media the user routed to
                        // "Same as files" with no custom folder. Just index it in place so file
                        // browsers/galleries that read Download can find it; no move, so the leaf
                        // name is unchanged and history stays valid.
                        TransferUtils.indexForGallery(context, finalFile)
                        promoteName
                    }
                }
            }

            is PartSource.ExternalPartFile -> {
                val src = partSource.file
                if (!src.isFile) return null
                val cleanName = TransferUtils.sanitizeIncomingFileName(finalName)
                val prefs = context.getSharedPreferences(FILE_BRIDGE_PREFS, Context.MODE_PRIVATE)
                val saveLocationUriString = prefs.getString("save_location_uri", null)
                val saveDir = if (saveLocationUriString != null) {
                    runCatching { DocumentFile.fromTreeUri(context, Uri.parse(saveLocationUriString)) }.getOrNull()
                } else {
                    null
                }
                val saveMediaTo = prefs.getString("save_media_to", TransferUtils.SAVE_MEDIA_GALLERY)
                    ?: TransferUtils.SAVE_MEDIA_GALLERY
                val routeToGallery = TransferUtils.routeMediaToGallery(cleanName, saveMediaTo)
                val saveTree = if (routeToGallery) null else saveDir

                val stagingDir = TransferUtils.receiveStagingDir(context)
                val reservedNonSaf = HashSet<String>()
                try { stagingDir.list()?.let { reservedNonSaf.addAll(it) } } catch (_: Exception) {}
                for (cat in arrayOf(TransferUtils.MediaCategory.IMAGE, TransferUtils.MediaCategory.VIDEO)) {
                    for (dir in TransferUtils.publicMediaDirs(cat)) {
                        try { dir.list()?.let { reservedNonSaf.addAll(it) } } catch (_: Exception) {}
                    }
                }
                for (other in TransferDaemon.activeSessions.values) {
                    if (!other.isIncoming) continue
                    try {
                        for (idx in 0 until other.localFileNames.size) {
                            other.localFileNames.getOrNull(idx)?.let { reservedNonSaf.add(it) }
                        }
                    } catch (_: Exception) {}
                }

                if (saveTree != null && saveTree.canWrite()) {
                    val safTreeNames: HashSet<String> = try {
                        saveTree.listFiles().mapNotNullTo(HashSet()) { it.name }
                    } catch (_: Exception) { HashSet() }
                    val reservedSaf = HashSet(safTreeNames).apply { addAll(reservedNonSaf) }
                    val targetName = TransferUtils.dedupeName(
                        emptyList(), cleanName, reservedSaf, reservePartSidecars = true
                    )
                    val tempPartName = "qs-${java.util.UUID.randomUUID()}.part"
                    val doc = saveTree.createFile("*/*", tempPartName) ?: return null
                    try {
                        val out = context.contentResolver.openOutputStream(doc.uri, "w") ?: run {
                            runCatching { doc.delete() }
                            return null
                        }
                        out.use { stream ->
                            src.inputStream().use { it.copyTo(stream, TRANSFER_BUFFER_SIZE) }
                        }
                    } catch (_: Exception) {
                        runCatching { doc.delete() }
                        return null
                    }
                    val promoted = promoteAndRoute(context, PartSource.SafDoc(doc, safTreeNames), targetName)
                    if (promoted == null) {
                        runCatching { doc.delete() }
                        return null
                    }
                    src.delete()
                    promoted
                } else {
                    if (!stagingDir.isDirectory && !stagingDir.mkdirs()) return null
                    val targetName = TransferUtils.dedupeName(
                        emptyList(), cleanName, reservedNonSaf, reservePartSidecars = true
                    )
                    val stagedPart = java.io.File(stagingDir, "qs-${java.util.UUID.randomUUID()}.part")
                    if (!src.renameTo(stagedPart)) {
                        try {
                            src.inputStream().use { input ->
                                java.io.FileOutputStream(stagedPart).use { output ->
                                    input.copyTo(output, TRANSFER_BUFFER_SIZE)
                                }
                            }
                            src.delete()
                        } catch (_: Exception) {
                            runCatching { stagedPart.delete() }
                            return null
                        }
                    }
                    val promoted = promoteAndRoute(
                        context,
                        PartSource.StagedFile(file = stagedPart, routeToGallery = routeToGallery),
                        targetName,
                    )
                    if (promoted == null) {
                        runCatching { stagedPart.delete() }
                        return null
                    }
                    promoted
                }
            }
        }
    }

    /** Bounds concurrent MediaStore publish copies. On API 29 EVERY non-SAF receive publishes
     *  (full-file copy through a pending row), so an unbounded launch-per-file would let a large
     *  batch flood Dispatchers.IO with simultaneous copies contending with the still-live receive
     *  stream — the exact completion-ack stall the async split exists to avoid. Two lanes keep the
     *  pipeline moving without saturating flash/MediaProvider. */
    private val publishGate = Semaphore(2)

    /** Publishes a promoted file out of its staging spot on its own coroutine: the MediaStore
     *  fallback re-copies the whole file, and done inline that would stall the next file's bytes
     *  and could blow the sender's 30s completion-ack window, flipping a fully delivered transfer
     *  to "paused" on the sender. The internal catch keeps any publish/history-write failure from
     *  reaching the receive loop's outer catch (which would pause the session); a cancel arriving
     *  after promotion still publishes — the file is fully received. [publish] returns the
     *  destination leaf name (null on failure); when the destination renamed the leaf (dedupe or
     *  MediaStore auto-rename), history is repointed at the real file. */
    private fun publishPromotedFileAsync(
        context: Context, session: TransferSession, fileIndex: Int, file: java.io.File,
        publish: (Context, java.io.File) -> String?
    ) {
        TransferDaemon.daemonScope.launch(Dispatchers.IO) {
            try {
                publishGate.withPermit {
                    val publishedName = publish(context, file)
                    if (publishedName != null && publishedName != file.name) {
                        recordLocalName(context, session, fileIndex, publishedName)
                    }
                }
            } catch (e: Exception) {
                // Best-effort: publishing must not fail an already-delivered transfer. Log so a
                // "received but not visible in gallery/history" report is diagnosable.
                TransportDiag.log("RX: publish of ${file.name} failed: ${e.message}")
            }
        }
    }

    fun resumeIncomingTransfer(context: Context, sessionId: String) {
        val session = TransferDaemon.activeSessions[sessionId] ?: return
        if (session.openAuthKey != null) return
        // Atomic claim of the paused state (same latch pattern as acceptOffer): a manual Resume tap
        // racing a scheduled auto-resume could both pass a plain check and spawn two download
        // coroutines appending into the same .part.
        synchronized(session) {
            if (!session.isIncoming || !session.isPaused) return
            session.isPaused = false
        }
        TransferHistoryManager.updateStatus(context, sessionId, "transferring")
        
        TransferDaemon.daemonScope.launch(Dispatchers.IO) {
            var socket: Socket? = null
            try {
                // Off-grid (p2p) sessions carry their own keys from the P2P_HELLO: the IP was never
                // paired, so there is no pairing-derived file key. The seal key is the negotiated
                // outcome (null = plaintext stream) and the handshake already set the v2 flag.
                val offGrid = session.p2pAuthKey != null
                val fileKey = if (offGrid) session.p2pSealKey else TransferKeys.fileKeyIfAead(context, session.targetIp)
                if (fileKey != null && !offGrid) session.fileGcmNegotiated = true
                // v2 only when BOTH peers advertise FGCM2; else fall back to the v1 "fgcm" flag. Pinned
                // via TOFU so a later FGCM2-strip forcing v1 is blocked (XP-DEF-01) — throws
                // DowngradeBlockedException, caught below like the FGCM1 gate.
                val useV2 = if (offGrid) fileKey != null else TransferKeys.useFileV2(context, session.targetIp, fileKey != null)
                if (useV2 && !offGrid) session.fileV2Negotiated = true
                // Bounded connect so a peer that vanished mid-transfer can't hang the resume on the
                // OS default SYN timeout (tens of seconds); mirrors Net.sendBytes.
                socket = Socket().apply { connect(InetSocketAddress(session.targetIp, Ports.FILE_TRANSFER), 8000) }
                socket.soTimeout = 10000
                // SocketConnection (not a raw getOutputStream()/getInputStream() pair) so the
                // AUTH2R challenge peek below and executeDownloadStream share the SAME
                // PushbackInputStream — see answerAcceptChallengeIfExpected's doc for why.
                val connection = SocketConnection(socket)
                val outStream = connection.output
                var trueOffset = session.currentOffset
                if (fileKey != null) {
                    // FileSeal records are not byte-seekable, so an AEAD resume restarts the
                    // in-progress file from chunk 0 (already-completed files are promoted out of the
                    // .part and are kept). offset 0 makes executeDownloadStream reopen the .part in
                    // overwrite mode, discarding the partial plaintext.
                    trueOffset = 0L
                } else if (session.currentFileIndex < session.localFileNames.size) {
                    val finalName = session.localFileNames[session.currentFileIndex]
                    // Probe the SAME destination the write path used: the session's pinned snapshot,
                    // not a live prefs read. Re-reading live here let a mid-transfer save-setting
                    // flip point this probe — and the next write pass — at the NEW destination while
                    // the .part sat in the OLD one, silently corrupting the resumed file
                    // (FOLLOWUPS-2026-07-06 #1). The prefs fallback is defensive only: localFileNames
                    // is non-empty (guard above), which means executeDownloadStream already ran and
                    // pinned the snapshot, so destResolved is true on every reachable path.
                    val saveLocationUriString: String?
                    val saveMediaTo: String
                    if (session.destResolved) {
                        saveLocationUriString = session.destSaveTreeUri
                        saveMediaTo = session.destSaveMediaTo
                    } else {
                        val prefs = context.getSharedPreferences(FILE_BRIDGE_PREFS, Context.MODE_PRIVATE)
                        saveLocationUriString = prefs.getString("save_location_uri", null)
                        saveMediaTo = prefs.getString("save_media_to", TransferUtils.SAVE_MEDIA_GALLERY) ?: TransferUtils.SAVE_MEDIA_GALLERY
                    }
                    // Match the write path's destination: gallery-bound media stages in the staging
                    // dir even when a custom file folder is set, so read its offset there, not the
                    // SAF tree. Probe the ".part" SIDECAR — that is where the write path streams the
                    // partial bytes; the bare finalName doesn't exist until promote, and a same-named
                    // foreign file at the destination would yield a bogus offset that corrupts the
                    // resumed file.
                    val partName = "$finalName.part"
                    val useSaf = saveLocationUriString != null && !TransferUtils.routeMediaToGallery(finalName, saveMediaTo)
                    if (useSaf) {
                        val saveDir = DocumentFile.fromTreeUri(context, Uri.parse(saveLocationUriString!!))
                        val targetFile = saveDir?.findFile(partName)
                        if (targetFile != null) {
                            trueOffset = targetFile.length()
                        }
                    } else {
                        val stagingDir = TransferUtils.receiveStagingDir(context)
                        val targetFile = java.io.File(stagingDir, partName)
                        if (targetFile.exists()) {
                            trueOffset = targetFile.length()
                        }
                    }
                }
                session.currentOffset = trueOffset

                // Carry the completion-ack request across a resume (off-grid sessions set this): without
                // it the sender's ackExpected=false, so it declares "completed" on its TCP write and drops
                // the session — the false-done + dead-resume bug, reopened on resume. Flags after the
                // offset are order-independent on both receivers, and a legacy sender ignores the extra
                // field. Mirrors the initial off-grid accept (QrScannerFragment ackSuffix).
                val ackSuffix = if (session.completionAckRequired) "|ack" else ""
                // Off-grid session: the sender wants proof of the HELLO's ECDH secret, not a pairing key.
                val p2pAuthKey = session.p2pAuthKey
                val authSuffix = if (p2pAuthKey != null) "|${OffGridResumeAuth.FLAG}" else ""
                // A sealed off-grid session resumes with "seal" (its ECDH key), never the LAN "fgcm"/
                // "fgcm2" flags, which would make the sender look for a pairing key.
                val aeadSuffix = when {
                    fileKey == null -> ""
                    offGrid -> "|${OffGridHandshake.ACCEPT_FLAG_SEAL}"
                    else -> "|${if (useV2) "fgcm2" else "fgcm"}"
                }
                val resumeCmd = "RESUME_REQUEST|${session.sessionId}|${session.currentFileIndex}|${session.currentOffset}$aeadSuffix$ackSuffix$authSuffix\n"
                outStream.write(resumeCmd.toByteArray(Charsets.UTF_8))
                outStream.flush()

                if (p2pAuthKey != null) {
                    if (!OffGridResumeAuth.answer(connection.input, connection.output, p2pAuthKey, session.sessionId)) {
                        throw java.io.IOException("sender refused the off-grid resume")
                    }
                } else {
                    answerAcceptChallengeIfExpected(context, connection, session.targetIp)
                }
                executeDownloadStream(context, connection, session, fileKey)
            } catch (e: DowngradeBlockedException) {
                // The sender's FileSeal capability vanished after a prior sealed transfer — refuse the
                // bytes in the clear. Terminal (cancelled), not paused, so we don't auto-retry into it.
                // Mark cancelled and drop the session from the active map (as every other terminal path
                // does) so it can't linger as a zombie or be re-driven by a later frame.
                TransportDiag.log("RX: $e")
                try { socket?.close() } catch (_: Exception) {}
                session.isCancelled = true
                TransferDaemon.removeActiveSession(sessionId)
                TransferHistoryManager.updateStatus(context, sessionId, "cancelled", session.currentFileIndex, session.currentOffset)
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                e.printStackTrace()
                try { socket?.close() } catch (_: Exception) {}
                session.isPaused = true
                TransferHistoryManager.updateStatus(context, sessionId, "paused", session.currentFileIndex, session.currentOffset)
                // A failed reconnect counts toward the bounded budget and backs off; only surface the
                // "couldn't reach the sender" toast once the budget is spent (or the user cancelled).
                if (!TransferDaemon.scheduleAutoResume(context, session)) {
                    withContext(Dispatchers.Main) {
                        Toast.makeText(context, context.getString(R.string.transfer_failed_connect_sender), Toast.LENGTH_SHORT).show()
                    }
                }
            }
        }
    }

    fun acceptOffer(context: Context, sessionId: String) {
        val session = TransferDaemon.activeSessions[sessionId] ?: return
        if (!session.isIncoming) return
        // One-shot per session object: a double-tap on the offer dialog/notification must not
        // spawn a second download coroutine writing the same .part (AND-19).
        synchronized(session) {
            if (session.acceptStarted) return
            session.acceptStarted = true
        }

        session.isPaused = false
        TransferHistoryManager.addRecord(context, TransferRecord(
            sessionId = sessionId,
            deviceName = session.senderName,
            direction = "incoming",
            fileNames = session.manifest.map { TransferUtils.manifestDisplayLeaf(it.first) },
            totalBytes = session.manifest.sumOf { it.second },
            timestamp = System.currentTimeMillis(),
            status = "transferring",
            filesCompleted = 0,
            totalFiles = session.totalFiles,
            fileSizes = session.manifest.map { it.second },
            currentFileOffset = 0L
        ))
        
        TransferDaemon.daemonScope.launch(Dispatchers.IO) {
            var socket: Socket? = null
            try {
                val openSealKey = session.openSealKey
                val openAuthKey = session.openAuthKey
                if (openSealKey != null && openAuthKey != null) {
                    socket = Socket().apply { connect(InetSocketAddress(session.targetIp, Ports.FILE_TRANSFER), 8000) }
                    socket.soTimeout = 10000
                    val connection = SocketConnection(socket)
                    val outStream = connection.output
                    val proofB64 = android.util.Base64.encodeToString(
                        OpenSendCrypto.acceptProof(openAuthKey, session.sessionId),
                        android.util.Base64.NO_WRAP
                    )
                    val acceptCmd = "ACCEPT_OFFER|${session.sessionId}|open|$proofB64\n"
                    outStream.write(acceptCmd.toByteArray(Charsets.UTF_8))
                    outStream.flush()
                    executeDownloadStream(context, connection, session, openSealKey)
                } else {
                    val fileKey = TransferKeys.fileKeyIfAead(context, session.targetIp)
                    if (fileKey != null) session.fileGcmNegotiated = true
                    // Choose the v2 FileSeal flag only when BOTH peers advertise FGCM2 (our own cap is
                    // implicit; the peer's is discovered). Otherwise fall back to the v1 "fgcm" flag. TOFU-
                    // pinned so a later FGCM2-strip forcing v1 is blocked (XP-DEF-01); throws on downgrade.
                    val useV2 = TransferKeys.useFileV2(context, session.targetIp, fileKey != null)
                    if (useV2) session.fileV2Negotiated = true
                    // Bounded connect so an unreachable sender fails fast instead of hanging on the OS
                    // default SYN timeout; mirrors Net.sendBytes.
                    socket = Socket().apply { connect(InetSocketAddress(session.targetIp, Ports.FILE_TRANSFER), 8000) }
                    socket.soTimeout = 10000
                    // SocketConnection (not a raw getOutputStream()/getInputStream() pair) so the
                    // AUTH2R challenge peek below and executeDownloadStream share the SAME
                    // PushbackInputStream — see answerAcceptChallengeIfExpected's doc for why.
                    val connection = SocketConnection(socket)
                    val outStream = connection.output
                    // Request authenticated (FileSeal) file bytes when both peers support it; "fgcm"/"fgcm2"
                    // tells the sender to seal (v1/v2). Legacy senders ignore the extra field and stream plaintext.
                    val fgcmFlag = if (useV2) "fgcm2" else "fgcm"
                    val acceptCmd = if (fileKey != null) "ACCEPT_OFFER|${session.sessionId}|$fgcmFlag\n" else "ACCEPT_OFFER|${session.sessionId}\n"
                    outStream.write(acceptCmd.toByteArray(Charsets.UTF_8))
                    outStream.flush()

                    answerAcceptChallengeIfExpected(context, connection, session.targetIp)
                    executeDownloadStream(context, connection, session, fileKey)
                }
            } catch (e: DowngradeBlockedException) {
                // The sender's FileSeal capability vanished after a prior sealed transfer — refuse the
                // bytes in the clear. Terminal (cancelled), not paused, so we don't auto-retry into it.
                // Mark cancelled and drop the session from the active map (as every other terminal path
                // does) so it can't linger as a zombie or be re-driven by a later frame.
                TransportDiag.log("RX: $e")
                try { socket?.close() } catch (_: Exception) {}
                session.isCancelled = true
                TransferDaemon.removeActiveSession(sessionId)
                TransferHistoryManager.updateStatus(context, sessionId, "cancelled", session.currentFileIndex, session.currentOffset)
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                e.printStackTrace()
                try { socket?.close() } catch (_: Exception) {}
                if (session.openAuthKey != null) {
                    session.isCancelled = true
                    TransferDaemon.removeActiveSession(sessionId)
                    TransferHistoryManager.updateStatus(context, sessionId, "cancelled", session.currentFileIndex, session.currentOffset)
                } else {
                    session.isPaused = true
                    TransferHistoryManager.updateStatus(context, sessionId, "paused", session.currentFileIndex, session.currentOffset)
                    // A momentary failure on the initial accept-connect auto-retries (bounded + backed off)
                    // before the transfer is left paused for a manual resume.
                    TransferDaemon.scheduleAutoResume(context, session)
                }
            }
        }
    }

    fun declineOffer(context: Context, sessionId: String) {
        val session = TransferDaemon.removeActiveSession(sessionId) ?: return
        if (!session.isIncoming) return

        TransferDaemon.daemonScope.launch(Dispatchers.IO) {
            Net.sendBytes(session.targetIp, Ports.FILE_TRANSFER, "DECLINE_OFFER|${session.sessionId}\n".toByteArray(Charsets.UTF_8), 5000)
        }
    }
}

