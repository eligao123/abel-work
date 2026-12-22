package org.mobileagent.v2.app.tool.approval.voice

import org.mobileagent.v2.app.model.LocalModelPackageItem
import org.mobileagent.v2.app.voice.plugins.ApprovalVoicePackContract
import org.mobileagent.v2.app.voice.plugins.OfflineAsrModelType
import org.mobileagent.v2.app.voice.plugins.OfflineVoicePackCatalog
import org.mobileagent.v2.app.voice.plugins.OfflineVoicePackDescriptor
import org.mobileagent.v2.app.voice.plugins.OfflineVoicePackManager
import org.mobileagent.v2.app.voice.plugins.OfflineVoicePackReadLease
import java.io.File
import java.io.FileInputStream
import java.security.MessageDigest
import java.util.Locale

enum class ApprovalAsrBackendKind {
    SENSE_VOICE,
    STREAMING_PARAFORMER,
    STREAMING_ZIPFORMER,
    NONE,
}

class VerifiedApprovalVoiceModels internal constructor(
    val senseVoiceModel: File,
    val senseVoiceTokens: File,
    val camPlusModel: File,
    private val lease: OfflineVoicePackReadLease,
    val speakerIdentity: SpeakerModelIdentity = SpeakerThresholdPolicy.CAMPPLUS_V1,
    val speakerEmbeddingDim: Int = 512,
    val asrBackend: ApprovalAsrBackendKind = ApprovalAsrBackendKind.SENSE_VOICE,
    val asrDirectory: File? = senseVoiceModel.parentFile,
) : AutoCloseable {
    val hasLocalAsr: Boolean get() = asrBackend != ApprovalAsrBackendKind.NONE

    fun isValid(): Boolean = lease.isValid()

    override fun close() = lease.close()
}

/** Resolves approval models only after size and SHA-256 checks under a directory lease. */
class ApprovalVoiceModels(private val packManager: OfflineVoicePackManager) {
    fun acquire(onRevoked: () -> Unit = {}): VerifiedApprovalVoiceModels? {
        val lease = packManager.acquireApprovalVoiceReadLease(onRevoked) ?: return null
        try {
            val asrPack = lease.asrPack() ?: lease.installedPack(OfflineVoicePackCatalog.PACK_SENSE_VOICE_SMALL)
                ?: return closeAndReject(lease)
            val (asrModelFile, asrTokensFile, asrBackend) = verifyAsrPack(asrPack.descriptor, asrPack.directory)
                ?: return closeAndReject(lease)

            val (camModel, speakerIdentity, embeddingDim) = verifyLeasedVoiceprint(lease)
                ?: return closeAndReject(lease)

            if (!lease.isValid()) return closeAndReject(lease)
            return VerifiedApprovalVoiceModels(
                senseVoiceModel = asrModelFile,
                senseVoiceTokens = asrTokensFile,
                camPlusModel = camModel,
                lease = lease,
                speakerIdentity = speakerIdentity,
                speakerEmbeddingDim = embeddingDim,
                asrBackend = asrBackend,
                asrDirectory = asrPack.directory,
            )
        } catch (_: Exception) {
            lease.close()
            return null
        }
    }

    /** Resolves only the active voiceprint model under a directory lease (for enrollment before ASR install). */
    fun acquireSpeakerOnly(onRevoked: () -> Unit = {}): VerifiedApprovalVoiceModels? {
        val lease = packManager.acquireSpeakerOnlyReadLease(onRevoked) ?: return null
        try {
            val (camModel, speakerIdentity, embeddingDim) = verifyLeasedVoiceprint(lease)
                ?: return closeAndReject(lease)
            if (!lease.isValid()) return closeAndReject(lease)
            return VerifiedApprovalVoiceModels(
                senseVoiceModel = camModel,
                senseVoiceTokens = camModel,
                camPlusModel = camModel,
                lease = lease,
                speakerIdentity = speakerIdentity,
                speakerEmbeddingDim = embeddingDim,
                asrBackend = ApprovalAsrBackendKind.NONE,
                asrDirectory = null,
            )
        } catch (_: Exception) {
            lease.close()
            return null
        }
    }

    private fun verifyAsrPack(
        descriptor: OfflineVoicePackDescriptor,
        dir: File,
    ): Triple<File, File, ApprovalAsrBackendKind>? {
        return when (descriptor.id) {
            OfflineVoicePackCatalog.PACK_SENSE_VOICE_SMALL -> {
                val model = verifyFile(File(dir, SENSE_MODEL), SENSE_MODEL_BYTES, SENSE_MODEL_SHA256) ?: return null
                val tokens = verifyFile(File(dir, SENSE_TOKENS), SENSE_TOKENS_BYTES, SENSE_TOKENS_SHA256) ?: return null
                Triple(model, tokens, ApprovalAsrBackendKind.SENSE_VOICE)
            }
            OfflineVoicePackCatalog.PACK_STREAMING_PARAFORMER,
            OfflineVoicePackCatalog.PACK_STREAMING_ZIPFORMER -> {
                for (spec in descriptor.files) {
                    val file = File(dir, spec.fileName)
                    if (!file.isFile || file.length() != spec.expectedBytes) return null
                    val actual = computeSha256(file)
                    if (!spec.matchesDigest(actual)) return null
                }
                val primaryFile = File(
                    dir,
                    if (descriptor.modelType == OfflineAsrModelType.STREAMING_PARAFORMER) {
                        "encoder.int8.onnx"
                    } else {
                        "encoder-epoch-99-avg-1.int8.onnx"
                    },
                )
                val tokensFile = File(dir, "tokens.txt")
                val backend = if (descriptor.modelType == OfflineAsrModelType.STREAMING_PARAFORMER) {
                    ApprovalAsrBackendKind.STREAMING_PARAFORMER
                } else {
                    ApprovalAsrBackendKind.STREAMING_ZIPFORMER
                }
                Triple(primaryFile, tokensFile, backend)
            }
            else -> null
        }
    }

    private fun verifyLeasedVoiceprint(
        lease: OfflineVoicePackReadLease,
    ): Triple<File, SpeakerModelIdentity, Int>? {
        val meta: LocalModelPackageItem? = lease.voiceprintMeta()
        if (meta != null) {
            val vpPack = lease.voiceprintPack() ?: return null
            val primaryEntry = meta.primaryOnnxFileName() ?: return null
            val camFile = File(vpPack.directory, primaryEntry)
            if (!camFile.isFile || camFile.length() <= 0L) return null
            val actualSha = computeSha256(camFile)
            if (meta.sha256.isNotBlank() && !meta.matchesDigest(actualSha)) return null
            val identity = SpeakerModelIdentity(
                modelId = meta.modelId,
                modelVersion = meta.version.ifBlank { "v1" },
                modelSha256 = actualSha,
            )
            return Triple(camFile, identity, meta.embeddingDim)
        }
        val legacyPack = lease.voiceprintPack()
            ?: lease.installedPack(ApprovalVoicePackContract.PACK_CAMPLUS_ZH_16K)
            ?: return null
        val camModel = verifyFile(
            legacyPack.file(ApprovalVoicePackContract.MODEL_FILE),
            ApprovalVoicePackContract.MODEL_BYTES,
            ApprovalVoicePackContract.MODEL_SHA256,
        ) ?: return null
        return Triple(camModel, SpeakerThresholdPolicy.CAMPPLUS_V1, 512)
    }

    private fun closeAndReject(lease: OfflineVoicePackReadLease): VerifiedApprovalVoiceModels? {
        lease.close()
        return null
    }

    internal fun verifyFile(file: File, expectedBytes: Long, expectedSha256: String): File? {
        if (!file.isFile || file.length() != expectedBytes) return null
        val actual = computeSha256(file)
        return file.takeIf { actual == expectedSha256.lowercase(Locale.ROOT) }
    }

    private fun computeSha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        FileInputStream(file).use { input ->
            val buffer = ByteArray(HASH_BUFFER_BYTES)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                if (count > 0) digest.update(buffer, 0, count)
            }
            buffer.fill(0)
        }
        return digest.digest().joinToString("") { byte -> "%02x".format(Locale.ROOT, byte) }
    }

    companion object {
        const val SENSE_MODEL: String = "model.int8.onnx"
        const val SENSE_TOKENS: String = "tokens.txt"
        const val SENSE_MODEL_BYTES: Long = 239_233_841L
        const val SENSE_MODEL_SHA256: String = "c71f0ce00bec95b07744e116345e33d8cbbe08cef896382cf907bf4b51a2cd51"
        const val SENSE_TOKENS_BYTES: Long = 315_894L
        const val SENSE_TOKENS_SHA256: String = "f449eb28dc567533d7fa59be34e2abca8784f771850c78a47fb731a31429a1dc"
        private const val HASH_BUFFER_BYTES: Int = 32 * 1024
    }
}
