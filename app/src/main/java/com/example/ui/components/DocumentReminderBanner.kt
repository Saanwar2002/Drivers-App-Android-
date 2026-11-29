package com.example.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AssignmentLate
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Description
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.data.model.DocumentComplianceSummary
import com.example.ui.theme.AnyRollerBgSecondary
import com.example.ui.theme.AnyRollerOrange
import com.example.ui.theme.AnyRollerRed
import com.example.ui.theme.AnyRollerTextMuted
import com.example.ui.theme.AnyRollerTextPrimary
import com.example.ui.theme.AnyRollerTextSecondary

/**
 * Dismissible once-per-24-hours compliance banner naming missing, rejected,
 * expired, or expiring-soon UK PHV documents.
 */
@Composable
fun DocumentReminderBanner(
    summary: DocumentComplianceSummary,
    onOpenDocuments: () -> Unit,
    onDismissFor24Hours: () -> Unit,
    modifier: Modifier = Modifier,
    bannerTestTag: String = "document_reminder_banner"
) {
    if (!summary.hasActionRequired) return
    val accent = if (summary.hasExpiredOrRejected) AnyRollerRed else AnyRollerOrange
    val icon = if (summary.hasExpiredOrRejected) Icons.Rounded.AssignmentLate else Icons.Rounded.Description

    Surface(
        onClick = onOpenDocuments,
        color = AnyRollerBgSecondary.copy(alpha = 0.96f),
        shape = RoundedCornerShape(16.dp),
        modifier = modifier
            .fillMaxWidth()
            .border(1.dp, accent.copy(alpha = 0.72f), RoundedCornerShape(16.dp))
            .testTag(bannerTestTag)
    ) {
        Row(
            modifier = Modifier.padding(start = 12.dp, top = 10.dp, bottom = 10.dp, end = 4.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(
                modifier = Modifier
                    .size(38.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .background(accent.copy(alpha = 0.16f)),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = icon,
                    contentDescription = null,
                    tint = accent,
                    modifier = Modifier.size(20.dp)
                )
            }
            Spacer(Modifier.width(10.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = summary.primaryHeadline,
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.Bold,
                    color = accent,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = summary.detailSummary,
                    style = MaterialTheme.typography.bodySmall,
                    color = AnyRollerTextSecondary,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
            }
            IconButton(
                onClick = onDismissFor24Hours,
                modifier = Modifier
                    .size(48.dp)
                    .testTag("dismiss_doc_reminder_banner")
            ) {
                Icon(
                    imageVector = Icons.Rounded.Close,
                    contentDescription = "Dismiss document reminder for 24 hours",
                    tint = AnyRollerTextMuted,
                    modifier = Modifier.size(18.dp)
                )
            }
        }
    }
}
