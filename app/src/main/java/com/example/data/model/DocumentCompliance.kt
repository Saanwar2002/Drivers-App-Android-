package com.example.data.model

import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale
import kotlin.math.floor

val REQUIRED_DRIVER_DOCUMENTS: List<Pair<String, String>> = listOf(
    "dvla_license" to "DVLA Driving Licence",
    "phv_license" to "PHV Driver Badge",
    "insurance" to "PHV Insurance Certificate",
    "mot" to "MOT Certificate",
    "logbook" to "Vehicle Logbook (V5C)"
)

const val DOCUMENT_EXPIRY_WARNING_DAYS = 28

enum class DocumentIssueKind(val priority: Int) {
    EXPIRED(0),
    REJECTED(1),
    EXPIRING_SOON(2),
    MISSING(3)
}

data class DocumentAttentionItem(
    val type: String,
    val label: String,
    val kind: DocumentIssueKind,
    val daysRemaining: Int? = null,
    val expiryDate: String? = null,
    val rejectionReason: String? = null
) {
    fun shortDescription(): String = when (kind) {
        DocumentIssueKind.EXPIRED -> "$label (expired)"
        DocumentIssueKind.REJECTED -> "$label (rejected)"
        DocumentIssueKind.MISSING -> "$label (missing)"
        DocumentIssueKind.EXPIRING_SOON -> when (val d = daysRemaining) {
            null -> "$label (expiring soon)"
            0 -> "$label (expires today)"
            1 -> "$label (expires tomorrow)"
            else -> "$label (expires in ${d}d)"
        }
    }
}

data class DocumentComplianceSummary(
    val items: List<DocumentAttentionItem> = emptyList()
) {
    val hasActionRequired: Boolean get() = items.isNotEmpty()

    val hasExpiredOrRejected: Boolean
        get() = items.any { it.kind == DocumentIssueKind.EXPIRED || it.kind == DocumentIssueKind.REJECTED }

    val hasCriticalBlocker: Boolean
        get() = items.any {
            it.kind == DocumentIssueKind.EXPIRED ||
                it.kind == DocumentIssueKind.REJECTED ||
                it.kind == DocumentIssueKind.MISSING
        }

    val soonestExpiringSoon: DocumentAttentionItem?
        get() = items.filter { it.kind == DocumentIssueKind.EXPIRING_SOON }
            .minByOrNull { it.daysRemaining ?: Int.MAX_VALUE }

    val primaryHeadline: String
        get() {
            val top = items.firstOrNull() ?: return "All Documents Verified"
            return if (items.size == 1) {
                when (top.kind) {
                    DocumentIssueKind.EXPIRED -> "${top.label} Expired"
                    DocumentIssueKind.REJECTED -> "${top.label} Rejected"
                    DocumentIssueKind.MISSING -> "Upload ${top.label}"
                    DocumentIssueKind.EXPIRING_SOON -> when (val d = top.daysRemaining) {
                        0 -> "${top.label} Expires Today"
                        1 -> "${top.label} Expires Tomorrow"
                        else -> "${top.label} Expires in ${d ?: 0} Days"
                    }
                }
            } else {
                when {
                    items.any { it.kind == DocumentIssueKind.EXPIRED } ->
                        "${items.size} Documents Need Urgent Renewal"
                    items.any { it.kind == DocumentIssueKind.REJECTED } ->
                        "${items.size} Documents Require Re-Upload"
                    items.any { it.kind == DocumentIssueKind.EXPIRING_SOON } ->
                        "${items.size} Documents Expiring or Incomplete"
                    else ->
                        "${items.size} Required Documents Missing"
                }
            }
        }

    val detailSummary: String
        get() {
            if (items.isEmpty()) return "All 5 UK PHV compliance documents are up to date."
            val preview = items.take(2).joinToString(" • ") { it.shortDescription() }
            val extra = if (items.size > 2) " +${items.size - 2} more" else ""
            return "$preview$extra. Tap to upload."
        }
}

fun parseDocumentExpiryMillis(raw: String?): Long? {
    val trimmed = raw?.trim()?.takeIf { it.isNotBlank() } ?: return null
    val patterns = listOf("yyyy-MM-dd", "dd/MM/yyyy", "yyyy/MM/dd", "dd-MM-yyyy")
    for (pattern in patterns) {
        val parsed = runCatching {
            SimpleDateFormat(pattern, Locale.UK).apply { isLenient = false }.parse(trimmed)?.time
        }.getOrNull()
        if (parsed != null) return parsed
    }
    return runCatching { java.time.Instant.parse(trimmed).toEpochMilli() }.getOrNull()
}

fun DriverProfile.evaluateDocumentCompliance(
    nowMs: Long = System.currentTimeMillis()
): DocumentComplianceSummary {
    val byType = verificationDocs.associateBy { it.type }
    val todayStartMs = Calendar.getInstance().apply {
        timeInMillis = nowMs
        set(Calendar.HOUR_OF_DAY, 0)
        set(Calendar.MINUTE, 0)
        set(Calendar.SECOND, 0)
        set(Calendar.MILLISECOND, 0)
    }.timeInMillis

    val issues = mutableListOf<DocumentAttentionItem>()
    for ((key, label) in REQUIRED_DRIVER_DOCUMENTS) {
        val doc = byType[key]
        if (doc == null) {
            issues += DocumentAttentionItem(
                type = key,
                label = label,
                kind = DocumentIssueKind.MISSING
            )
            continue
        }
        val statusLower = doc.status.lowercase(Locale.UK)
        val expMs = parseDocumentExpiryMillis(doc.expiryDate)
        val daysRemaining = expMs?.let { exp ->
            val expDayStart = Calendar.getInstance().apply {
                timeInMillis = exp
                set(Calendar.HOUR_OF_DAY, 0)
                set(Calendar.MINUTE, 0)
                set(Calendar.SECOND, 0)
                set(Calendar.MILLISECOND, 0)
            }.timeInMillis
            floor((expDayStart - todayStartMs) / 86_400_000.0).toInt()
        }

        when {
            statusLower == "expired" || (daysRemaining != null && daysRemaining < 0) -> {
                issues += DocumentAttentionItem(
                    type = key,
                    label = label,
                    kind = DocumentIssueKind.EXPIRED,
                    daysRemaining = daysRemaining,
                    expiryDate = doc.expiryDate,
                    rejectionReason = doc.rejectionReason
                )
            }
            statusLower == "rejected" -> {
                issues += DocumentAttentionItem(
                    type = key,
                    label = label,
                    kind = DocumentIssueKind.REJECTED,
                    daysRemaining = daysRemaining,
                    expiryDate = doc.expiryDate,
                    rejectionReason = doc.rejectionReason
                )
            }
            statusLower !in setOf("approved", "verified", "pending") -> {
                issues += DocumentAttentionItem(
                    type = key,
                    label = label,
                    kind = DocumentIssueKind.MISSING,
                    daysRemaining = daysRemaining,
                    expiryDate = doc.expiryDate
                )
            }
            daysRemaining != null && daysRemaining <= DOCUMENT_EXPIRY_WARNING_DAYS -> {
                issues += DocumentAttentionItem(
                    type = key,
                    label = label,
                    kind = DocumentIssueKind.EXPIRING_SOON,
                    daysRemaining = daysRemaining,
                    expiryDate = doc.expiryDate
                )
            }
        }
    }

    val sorted = issues.sortedWith(
        compareBy<DocumentAttentionItem> { it.kind.priority }
            .thenBy { it.daysRemaining ?: Int.MAX_VALUE }
    )
    return DocumentComplianceSummary(sorted)
}
