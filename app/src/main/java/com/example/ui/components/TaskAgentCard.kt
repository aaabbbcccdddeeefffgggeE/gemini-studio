package com.example.ui.components

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Base64
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.OpenInNew
import androidx.compose.material.icons.rounded.BookmarkAdded
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.ExpandLess
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.Language
import androidx.compose.material.icons.rounded.OpenInBrowser
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PauseCircle
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material.icons.rounded.Timer
import androidx.compose.material.icons.rounded.TravelExplore
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.model.PoolSlotStatus
import com.example.model.TaskAgentPhase
import com.example.model.TaskAgentState
import com.example.model.TaskEngineProfile
import com.example.model.TaskPlanStage
import com.example.model.TaskPlanStageStatus
import com.example.model.TaskPoolSlot
import com.example.model.TaskPoolState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Composable
fun TaskPoolStatusBanner(
    poolState: TaskPoolState,
    commanderThinkingLabel: String,
    engineProfile: TaskEngineProfile = TaskEngineProfile.HYDROGEN_ARENA_HAIKU,
    onOpenWebLogin: () -> Unit,
    modifier: Modifier = Modifier
) {
    val readyCount = poolState.readyCountFor(engineProfile)
    val totalCount = poolState.totalCountFor(engineProfile)
    val needsLogin = poolState.needsLoginFor(engineProfile)

    Surface(
        shape = RoundedCornerShape(16.dp),
        color = if (needsLogin) {
            MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.72f)
        } else {
            MaterialTheme.colorScheme.surfaceContainer
        },
        border = BorderStroke(
            width = 1.dp,
            color = if (needsLogin) {
                MaterialTheme.colorScheme.error.copy(alpha = 0.55f)
            } else {
                MaterialTheme.colorScheme.outlineVariant
            }
        ),
        modifier = modifier
            .fillMaxWidth()
            .testTag("task_pool_status_banner")
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 9.dp),
            verticalArrangement = Arrangement.spacedBy(7.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(
                    text = when {
                        needsLogin && engineProfile == TaskEngineProfile.HYDROGEN_ARENA_HAIKU ->
                            stringResource(R.string.task_pool_arena_login_needed)
                        needsLogin -> stringResource(R.string.task_pool_login_needed)
                        readyCount < totalCount -> stringResource(R.string.task_pool_warming, readyCount, totalCount)
                        else -> stringResource(R.string.task_pool_ready, readyCount, totalCount)
                    },
                    style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.Medium),
                    color = if (needsLogin) {
                        MaterialTheme.colorScheme.onErrorContainer
                    } else {
                        MaterialTheme.colorScheme.onSurface
                    },
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )

                Spacer(modifier = Modifier.width(8.dp))

                Surface(
                    shape = RoundedCornerShape(999.dp),
                    color = MaterialTheme.colorScheme.secondaryContainer
                ) {
                    Text(
                        text = engineProfile.badge,
                        style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Medium),
                        color = MaterialTheme.colorScheme.onSecondaryContainer,
                        maxLines = 1,
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp)
                    )
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                when (engineProfile) {
                    TaskEngineProfile.HYDROGEN_ARENA_HAIKU -> {
                        PoolSlotDotChip(
                            label = "Main · 4 Hydrogen High",
                            status = poolState.mainStatus,
                            isActiveSlot = true
                        )
                        PoolSlotDotChip(
                            label = "Arena · Haiku High",
                            status = poolState.arenaStatus,
                            isActiveSlot = true
                        )
                    }
                    TaskEngineProfile.HYDROGEN_LIVE_THINKING -> {
                        PoolSlotDotChip(
                            label = "Main · $commanderThinkingLabel",
                            status = poolState.mainStatus,
                            isActiveSlot = false
                        )
                        PoolSlotDotChip(
                            label = "Live · 3.8 Ext",
                            status = poolState.low1Status,
                            isActiveSlot = poolState.activeLowSlot == TaskPoolSlot.LOW_1
                        )
                    }
                    TaskEngineProfile.HYDROGEN_HIGH_SOLO -> {
                        PoolSlotDotChip(
                            label = "Main · $commanderThinkingLabel",
                            status = poolState.mainStatus,
                            isActiveSlot = false
                        )
                        PoolSlotDotChip(
                            label = "Hydrogen-1",
                            status = poolState.low1Status,
                            isActiveSlot = poolState.activeLowSlot == TaskPoolSlot.LOW_1
                        )
                        PoolSlotDotChip(
                            label = "Hydrogen-2",
                            status = poolState.low2Status,
                            isActiveSlot = poolState.activeLowSlot == TaskPoolSlot.LOW_2
                        )
                    }
                }
            }

            if (needsLogin) {
                Button(
                    onClick = onOpenWebLogin,
                    modifier = Modifier
                        .fillMaxWidth()
                        .minimumInteractiveComponentSize()
                        .testTag("task_pool_login_button")
                ) {
                    Text(stringResource(R.string.action_open_web_login))
                }
            }
        }
    }
}

@Composable
private fun PoolSlotDotChip(
    label: String,
    status: PoolSlotStatus,
    isActiveSlot: Boolean
) {
    val dotColor = when (status) {
        PoolSlotStatus.READY -> MaterialTheme.colorScheme.secondary
        PoolSlotStatus.BUSY -> MaterialTheme.colorScheme.primary
        PoolSlotStatus.LOGIN_REQUIRED -> MaterialTheme.colorScheme.error
        PoolSlotStatus.LOADING -> MaterialTheme.colorScheme.tertiary
        PoolSlotStatus.UNINITIALIZED -> MaterialTheme.colorScheme.outline
    }
    Surface(
        shape = RoundedCornerShape(999.dp),
        color = if (isActiveSlot && (status == PoolSlotStatus.READY || status == PoolSlotStatus.BUSY)) {
            MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.55f)
        } else {
            MaterialTheme.colorScheme.surfaceContainerHigh
        }
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 7.dp, vertical = 3.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            Box(
                modifier = Modifier
                    .size(6.dp)
                    .clip(CircleShape)
                    .background(dotColor)
            )
            Text(
                text = label,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1
            )
        }
    }
}

@Composable
fun TaskAgentLiveCard(
    taskState: TaskAgentState,
    onOpenBrowser: () -> Unit,
    onPauseAndTakeOver: () -> Unit,
    onResume: () -> Unit,
    onConfirmPendingAction: () -> Unit = {},
    onCancelPendingAction: () -> Unit = {},
    onToggleMinimized: () -> Unit = {},
    onStop: () -> Unit,
    onDismissCompleted: () -> Unit = {},
    modifier: Modifier = Modifier
) {
    if (taskState.phase == TaskAgentPhase.IDLE) return

    var showAllSteps by remember { mutableStateOf(false) }
    val previewBitmap by produceState<ImageBitmap?>(
        initialValue = null,
        key1 = taskState.latestScreenshotBase64
    ) {
        val raw = taskState.latestScreenshotBase64
        value = if (raw.isNullOrBlank()) {
            null
        } else {
            withContext(Dispatchers.Default) {
                decodeBase64ImageBitmap(raw)
            }
        }
    }

    val phaseTitle = when (taskState.phase) {
        TaskAgentPhase.PLANNING -> stringResource(R.string.task_phase_planning)
        TaskAgentPhase.EXECUTING_STEP -> stringResource(
            R.string.task_phase_executing,
            taskState.stepCount.coerceAtLeast(1)
        )
        TaskAgentPhase.REVIEWING -> stringResource(R.string.task_phase_reviewing)
        TaskAgentPhase.PAUSED_FOR_HUMAN -> stringResource(R.string.task_phase_paused_human)
        TaskAgentPhase.PAUSED_BY_USER -> stringResource(R.string.task_phase_paused_user)
        TaskAgentPhase.AWAITING_CONFIRMATION -> stringResource(R.string.task_phase_awaiting_confirmation)
        TaskAgentPhase.COMPLETED -> stringResource(R.string.task_phase_completed)
        TaskAgentPhase.ERROR -> stringResource(R.string.task_phase_error)
        TaskAgentPhase.IDLE -> ""
    }

    Card(
        shape = RoundedCornerShape(24.dp),
        colors = CardDefaults.cardColors(
            containerColor = when {
                taskState.isAwaitingConfirmation -> MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.24f)
                taskState.isPaused -> MaterialTheme.colorScheme.surfaceContainerHigh
                else -> MaterialTheme.colorScheme.surfaceContainerLow
            }
        ),
        border = BorderStroke(
            width = 1.dp,
            color = when {
                taskState.isAwaitingConfirmation -> MaterialTheme.colorScheme.error.copy(alpha = 0.75f)
                taskState.isPaused -> MaterialTheme.colorScheme.primary.copy(alpha = 0.65f)
                else -> MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.75f)
            }
        ),
        modifier = modifier
            .fillMaxWidth()
            .testTag("task_agent_live_card")
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            if (taskState.isRunning) {
                LinearProgressIndicator(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(2.5.dp),
                    color = MaterialTheme.colorScheme.primary,
                    trackColor = MaterialTheme.colorScheme.surfaceContainerHighest
                )
            }
            Column(
                modifier = Modifier.padding(horizontal = 16.dp, vertical = if (taskState.isCardMinimized) 10.dp else 14.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                // Header row: Gemini two-star / status emblem, phase & goal, checkpoint/profile badge & minimize/dismiss
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable(onClick = onToggleMinimized),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        modifier = Modifier.weight(1f)
                    ) {
                        when {
                            taskState.isRunning -> Box(
                                modifier = Modifier.size(24.dp),
                                contentAlignment = Alignment.Center
                            ) {
                                GeminiTwoStarsIcon(size = 22.dp)
                            }
                            taskState.phase == TaskAgentPhase.COMPLETED -> Icon(
                                imageVector = Icons.Rounded.CheckCircle,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.secondary,
                                modifier = Modifier.size(22.dp)
                            )
                            taskState.isAwaitingConfirmation || taskState.phase == TaskAgentPhase.ERROR -> Icon(
                                imageVector = Icons.Rounded.ErrorOutline,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.error,
                                modifier = Modifier.size(22.dp)
                            )
                            taskState.isPaused -> Icon(
                                imageVector = Icons.Rounded.PauseCircle,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.size(22.dp)
                            )
                            else -> Icon(
                                imageVector = Icons.Rounded.TravelExplore,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.size(22.dp)
                            )
                        }
                        Column(modifier = Modifier.weight(1f)) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                Text(
                                    text = phaseTitle,
                                    style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                                    color = MaterialTheme.colorScheme.onSurface,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f, fill = false)
                                )
                                if (taskState.hasResumableCheckpoint && taskState.isPaused) {
                                    Surface(
                                        shape = RoundedCornerShape(999.dp),
                                        color = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.78f),
                                        modifier = Modifier.testTag("task_checkpoint_badge")
                                    ) {
                                        Text(
                                            text = stringResource(
                                                R.string.task_checkpoint_badge,
                                                taskState.stepCount.coerceAtLeast(1)
                                            ),
                                            style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Medium),
                                            color = MaterialTheme.colorScheme.onSecondaryContainer,
                                            maxLines = 1,
                                            modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp)
                                        )
                                    }
                                }
                            }
                            val subtitleText = when {
                                taskState.isCardMinimized && taskState.liveActivityText.isNotBlank() && taskState.isRunning ->
                                    taskState.liveActivityText
                                taskState.goal.isNotBlank() -> taskState.goal
                                else -> ""
                            }
                            if (subtitleText.isNotBlank()) {
                                Text(
                                    text = subtitleText,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                        }
                    }

                    Row(verticalAlignment = Alignment.CenterVertically) {
                        if (!taskState.isCardMinimized) {
                            Surface(
                                shape = RoundedCornerShape(999.dp),
                                color = MaterialTheme.colorScheme.surfaceContainerHigh
                            ) {
                                Text(
                                    text = taskState.engineProfile.badge,
                                    style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Medium),
                                    color = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.padding(horizontal = 9.dp, vertical = 4.dp)
                                )
                            }
                        }
                        IconButton(
                            onClick = onToggleMinimized,
                            modifier = Modifier
                                .minimumInteractiveComponentSize()
                                .testTag("task_card_minimize_button")
                        ) {
                            Icon(
                                imageVector = if (taskState.isCardMinimized) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore,
                                contentDescription = stringResource(
                                    if (taskState.isCardMinimized) R.string.task_card_expand_cd else R.string.task_card_minimize_cd
                                )
                            )
                        }
                        if (!taskState.isRunning && !taskState.needsUserAttention) {
                            IconButton(
                                onClick = onDismissCompleted,
                                modifier = Modifier
                                    .minimumInteractiveComponentSize()
                                    .testTag("task_card_dismiss_button")
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.Close,
                                    contentDescription = stringResource(R.string.action_close),
                                    modifier = Modifier.size(18.dp)
                                )
                            }
                        }
                    }
                }

                AnimatedVisibility(visible = !taskState.isCardMinimized) {
                    val bodyScrollState = rememberScrollState()
                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(max = 330.dp)
                                .verticalScroll(bodyScrollState)
                                .testTag("task_card_scrollable_body"),
                            verticalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                        // Live model activity indicator (what the model is doing right now)
                    val activityText = taskState.liveActivityText.trim()
                    if (activityText.isNotBlank() && (taskState.isRunning || taskState.rateLimitCooldownSeconds != null)) {
                        Surface(
                            shape = RoundedCornerShape(12.dp),
                            color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.45f),
                            border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.25f)),
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("task_live_activity_banner")
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                CircularProgressIndicator(
                                    modifier = Modifier.size(14.dp),
                                    strokeWidth = 2.dp,
                                    color = MaterialTheme.colorScheme.primary
                                )
                                Text(
                                    text = activityText,
                                    style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.Medium),
                                    color = MaterialTheme.colorScheme.onSurface,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f)
                                )
                            }
                        }
                    }

                    // Rate-limit (429) cooldown banner when waiting to retry
                    val rateCooldown = taskState.rateLimitCooldownSeconds
                    if (rateCooldown != null && rateCooldown > 0) {
                        Surface(
                            shape = RoundedCornerShape(12.dp),
                            color = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.65f),
                            border = BorderStroke(1.dp, MaterialTheme.colorScheme.error.copy(alpha = 0.45f)),
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("task_rate_limit_banner")
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.Timer,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.error,
                                    modifier = Modifier.size(16.dp)
                                )
                                Text(
                                    text = stringResource(R.string.task_rate_limit_cooldown, rateCooldown),
                                    style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.Medium),
                                    color = MaterialTheme.colorScheme.onErrorContainer,
                                    modifier = Modifier.weight(1f)
                                )
                            }
                        }
                    }

                    // Compact internal self-plan card (1-3 bullets)
                    if (taskState.selfPlanLines.isNotEmpty()) {
                        Surface(
                            shape = RoundedCornerShape(12.dp),
                            color = MaterialTheme.colorScheme.surfaceContainer,
                            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f)),
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("task_self_plan_card")
                        ) {
                            Column(
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                                verticalArrangement = Arrangement.spacedBy(3.dp)
                            ) {
                                Text(
                                    text = stringResource(R.string.task_self_plan_header),
                                    style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
                                    color = MaterialTheme.colorScheme.primary
                                )
                                taskState.selfPlanLines.take(3).forEachIndexed { idx, line ->
                                    Text(
                                        text = "${idx + 1}. $line",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                            }
                        }
                    }

                    // Live countdown timer banner (when timer action is active)
                    val remainingSec = taskState.timerRemainingSeconds
                    if (remainingSec != null) {
                        val totalSec = (taskState.timerTotalSeconds ?: remainingSec).coerceAtLeast(1)
                        val progress = (remainingSec.toFloat() / totalSec.toFloat()).coerceIn(0f, 1f)
                        Surface(
                            shape = RoundedCornerShape(12.dp),
                            color = MaterialTheme.colorScheme.tertiaryContainer.copy(alpha = 0.65f),
                            border = BorderStroke(1.dp, MaterialTheme.colorScheme.tertiary.copy(alpha = 0.45f)),
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("task_timer_banner")
                        ) {
                            Column(
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 9.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    Icon(
                                        imageVector = Icons.Rounded.Timer,
                                        contentDescription = null,
                                        tint = MaterialTheme.colorScheme.onTertiaryContainer,
                                        modifier = Modifier.size(18.dp)
                                    )
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(
                                            text = if (remainingSec > 0) {
                                                stringResource(R.string.task_timer_running, remainingSec)
                                            } else {
                                                stringResource(R.string.task_timer_done)
                                            },
                                            style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                                            color = MaterialTheme.colorScheme.onTertiaryContainer
                                        )
                                        taskState.timerLabel?.takeIf { it.isNotBlank() }?.let { reason ->
                                            Text(
                                                text = reason,
                                                style = MaterialTheme.typography.labelSmall,
                                                color = MaterialTheme.colorScheme.onTertiaryContainer.copy(alpha = 0.85f),
                                                maxLines = 2,
                                                overflow = TextOverflow.Ellipsis
                                            )
                                        }
                                    }
                                }
                                LinearProgressIndicator(
                                    progress = { progress },
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .height(4.dp)
                                        .clip(RoundedCornerShape(999.dp)),
                                    color = MaterialTheme.colorScheme.tertiary,
                                    trackColor = MaterialTheme.colorScheme.onTertiaryContainer.copy(alpha = 0.16f)
                                )
                            }
                        }
                    }

                    // Incremental Gemini-style Plan Stages Vertical Timeline
                    if (taskState.planStages.isNotEmpty()) {
                        TaskPlanStagesTimeline(
                            stages = taskState.planStages,
                            currentSubgoal = taskState.currentSubgoal,
                            isCompleted = taskState.phase == TaskAgentPhase.COMPLETED,
                            profileBadge = taskState.engineProfile.badge
                        )
                    } else if (taskState.planSummary.isNotBlank() || (taskState.currentSubgoal.isNotBlank() && taskState.phase != TaskAgentPhase.COMPLETED)) {
                        Surface(
                            shape = RoundedCornerShape(12.dp),
                            color = MaterialTheme.colorScheme.surfaceContainer,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Column(
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                                verticalArrangement = Arrangement.spacedBy(4.dp)
                            ) {
                                if (taskState.planSummary.isNotBlank()) {
                                    Text(
                                        text = "${stringResource(R.string.task_plan_header)}: ${taskState.planSummary}",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurface
                                    )
                                }
                                if (taskState.currentSubgoal.isNotBlank() && taskState.phase != TaskAgentPhase.COMPLETED) {
                                    Text(
                                        text = "${stringResource(R.string.task_subgoal_prefix)} ${taskState.currentSubgoal}",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.primary
                                    )
                                }
                            }
                        }
                    }

                    // Extracted Facts panel from TaskScratchpad (live Gemini-style gathered key findings)
                    val extractedFacts = taskState.scratchpad.extractedFacts
                    if (extractedFacts.isNotEmpty()) {
                        Surface(
                            shape = RoundedCornerShape(14.dp),
                            color = MaterialTheme.colorScheme.surfaceContainer,
                            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.65f)),
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("task_scratchpad_facts_card")
                        ) {
                            Column(
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 9.dp),
                                verticalArrangement = Arrangement.spacedBy(5.dp)
                            ) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                                ) {
                                    Icon(
                                        imageVector = Icons.Rounded.BookmarkAdded,
                                        contentDescription = null,
                                        tint = MaterialTheme.colorScheme.secondary,
                                        modifier = Modifier.size(15.dp)
                                    )
                                    Text(
                                        text = stringResource(R.string.task_facts_header),
                                        style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                                        color = MaterialTheme.colorScheme.onSurface
                                    )
                                }
                                extractedFacts.takeLast(4).forEach { fact ->
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                                        verticalAlignment = Alignment.Top
                                    ) {
                                        Text(
                                            text = "${fact.key}:",
                                            style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
                                            color = MaterialTheme.colorScheme.primary,
                                            maxLines = 1
                                        )
                                        Text(
                                            text = fact.value,
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            maxLines = 2,
                                            overflow = TextOverflow.Ellipsis,
                                            modifier = Modifier.weight(1f)
                                        )
                                    }
                                }
                            }
                        }
                    }

                    // Live Site Preview card with Gemini browser chrome strip (tappable to expand full TaskBrowser)
                    if (previewBitmap != null || (taskState.currentUrl.isNotBlank() && taskState.currentUrl != "about:blank")) {
                        val previewHost = remember(taskState.currentUrl) {
                            taskState.currentUrl
                                .removePrefix("https://")
                                .removePrefix("http://")
                                .removePrefix("www.")
                                .substringBefore('/')
                                .ifBlank { taskState.pageTitle.ifBlank { "Browser" } }
                        }
                        Surface(
                            shape = RoundedCornerShape(16.dp),
                            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.75f)),
                            color = MaterialTheme.colorScheme.surfaceContainer,
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable(onClick = onOpenBrowser)
                                .testTag("task_card_live_preview")
                        ) {
                            Column(modifier = Modifier.fillMaxWidth()) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .background(MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.75f))
                                        .padding(horizontal = 10.dp, vertical = 6.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.SpaceBetween
                                ) {
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                                        modifier = Modifier.weight(1f)
                                    ) {
                                        Icon(
                                            imageVector = Icons.Rounded.Language,
                                            contentDescription = null,
                                            tint = MaterialTheme.colorScheme.primary,
                                            modifier = Modifier.size(14.dp)
                                        )
                                        Text(
                                            text = taskState.pageTitle.takeIf { it.isNotBlank() } ?: previewHost,
                                            style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Medium),
                                            color = MaterialTheme.colorScheme.onSurface,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    }
                                    Spacer(modifier = Modifier.width(6.dp))
                                    Icon(
                                        imageVector = Icons.AutoMirrored.Rounded.OpenInNew,
                                        contentDescription = stringResource(R.string.task_preview_tap_to_open),
                                        tint = MaterialTheme.colorScheme.primary,
                                        modifier = Modifier.size(14.dp)
                                    )
                                }
                                if (previewBitmap != null) {
                                    Box(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .height(132.dp)
                                    ) {
                                        Image(
                                            bitmap = previewBitmap!!,
                                            contentDescription = stringResource(R.string.task_live_preview_cd),
                                            alignment = Alignment.TopCenter,
                                            contentScale = ContentScale.Crop,
                                            modifier = Modifier.fillMaxSize()
                                        )
                                        Box(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .align(Alignment.BottomCenter)
                                                .background(
                                                    Brush.verticalGradient(
                                                        colors = listOf(
                                                            Color.Transparent,
                                                            MaterialTheme.colorScheme.scrim.copy(alpha = 0.72f)
                                                        )
                                                    )
                                                )
                                                .padding(horizontal = 10.dp, vertical = 6.dp)
                                        ) {
                                            Row(
                                                modifier = Modifier.fillMaxWidth(),
                                                horizontalArrangement = Arrangement.SpaceBetween,
                                                verticalAlignment = Alignment.CenterVertically
                                            ) {
                                                Text(
                                                    text = previewHost,
                                                    style = MaterialTheme.typography.labelSmall,
                                                    color = Color.White,
                                                    maxLines = 1,
                                                    overflow = TextOverflow.Ellipsis,
                                                    modifier = Modifier.weight(1f)
                                                )
                                                Spacer(modifier = Modifier.width(8.dp))
                                                Text(
                                                    text = stringResource(R.string.task_preview_tap_to_open),
                                                    style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Medium),
                                                    color = Color.White
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }

                    val pending = taskState.pendingConfirmation
                    if (taskState.isAwaitingConfirmation && pending != null) {
                        Surface(
                            shape = RoundedCornerShape(14.dp),
                            color = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.45f),
                            border = BorderStroke(1.dp, MaterialTheme.colorScheme.error.copy(alpha = 0.65f)),
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("task_card_confirmation_panel")
                        ) {
                            Column(
                                modifier = Modifier.padding(12.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Text(
                                    text = pending.title,
                                    style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                                    color = MaterialTheme.colorScheme.error
                                )
                                Text(
                                    text = pending.description,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurface
                                )
                                if (pending.detailsSummary.isNotBlank()) {
                                    Text(
                                        text = pending.detailsSummary,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    Button(
                                        onClick = onConfirmPendingAction,
                                        modifier = Modifier
                                            .weight(1f)
                                            .minimumInteractiveComponentSize()
                                            .testTag("task_card_confirm_button")
                                    ) {
                                        Text(stringResource(R.string.task_confirm_execute), maxLines = 1)
                                    }
                                    OutlinedButton(
                                        onClick = onOpenBrowser,
                                        modifier = Modifier
                                            .minimumInteractiveComponentSize()
                                            .testTag("task_card_manual_pay_button")
                                    ) {
                                        Text(stringResource(R.string.task_confirm_manual), maxLines = 1)
                                    }
                                    OutlinedButton(
                                        onClick = onCancelPendingAction,
                                        modifier = Modifier
                                            .minimumInteractiveComponentSize()
                                            .testTag("task_card_cancel_confirm_button")
                                    ) {
                                        Text(stringResource(R.string.task_confirm_cancel), maxLines = 1)
                                    }
                                }
                            }
                        }
                    } else if (taskState.isPaused && !taskState.pauseReason.isNullOrBlank()) {
                        Surface(
                            shape = RoundedCornerShape(10.dp),
                            color = MaterialTheme.colorScheme.secondaryContainer
                        ) {
                            Text(
                                text = taskState.pauseReason,
                                style = MaterialTheme.typography.bodySmall.copy(fontWeight = FontWeight.Medium),
                                color = MaterialTheme.colorScheme.onSecondaryContainer,
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp)
                            )
                        }
                    }

                    // Gemini-style Step Timeline
                    if (taskState.stepLogs.isNotEmpty()) {
                        val visibleLogs = if (showAllSteps) taskState.stepLogs else taskState.stepLogs.takeLast(3)
                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            if (taskState.stepLogs.size > 3) {
                                Text(
                                    text = if (showAllSteps) "Свернуть шаги (${taskState.stepLogs.size})" else "Показать все шаги (${taskState.stepLogs.size})",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier
                                        .clickable { showAllSteps = !showAllSteps }
                                        .padding(vertical = 2.dp)
                                        .testTag("task_card_expand_steps_button")
                                )
                            }
                            visibleLogs.forEach { log ->
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.Top,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    Box(
                                        modifier = Modifier
                                            .padding(top = 5.dp)
                                            .size(8.dp)
                                            .clip(CircleShape)
                                            .background(
                                                when {
                                                    log.isPauseOrError -> MaterialTheme.colorScheme.error
                                                    log.actor == "Готово" || log.actor == "Подтверждено" -> MaterialTheme.colorScheme.secondary
                                                    else -> MaterialTheme.colorScheme.primary
                                                }
                                            )
                                    )
                                    Column(
                                        modifier = Modifier.weight(1f),
                                        verticalArrangement = Arrangement.spacedBy(2.dp)
                                    ) {
                                        Text(
                                            text = "#${log.stepNumber} ${log.summary}",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = if (log.isPauseOrError) {
                                                MaterialTheme.colorScheme.error
                                            } else {
                                                MaterialTheme.colorScheme.onSurface
                                            },
                                            maxLines = 2,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                        if (!log.slotTag.isNullOrBlank() || !log.coordinatesText.isNullOrBlank()) {
                                            Row(
                                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                                verticalAlignment = Alignment.CenterVertically
                                            ) {
                                                log.slotTag?.takeIf { it.isNotBlank() }?.let { slot ->
                                                    Text(
                                                        text = slot,
                                                        style = MaterialTheme.typography.labelSmall,
                                                        color = MaterialTheme.colorScheme.primary
                                                    )
                                                }
                                                log.coordinatesText?.takeIf { it.isNotBlank() }?.let { coords ->
                                                    Text(
                                                        text = coords,
                                                        style = MaterialTheme.typography.labelSmall.copy(
                                                            fontFamily = FontFamily.Monospace
                                                        ),
                                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                                    )
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                    }

                    if (bodyScrollState.canScrollForward || bodyScrollState.canScrollBackward) {
                        HorizontalDivider(
                            color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f)
                        )
                    }

                    // Action Controls (all touch targets >= 48dp, pinned below scrollable steps)
                    if (!taskState.isAwaitingConfirmation) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            FilledTonalButton(
                                onClick = onOpenBrowser,
                                modifier = Modifier
                                    .weight(1f)
                                    .minimumInteractiveComponentSize()
                                    .testTag("task_card_open_browser_button")
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.OpenInBrowser,
                                    contentDescription = null,
                                    modifier = Modifier.size(16.dp)
                                )
                                Spacer(modifier = Modifier.width(5.dp))
                                Text(
                                    text = if (taskState.isPaused) {
                                        stringResource(R.string.task_action_open_login)
                                    } else {
                                        stringResource(R.string.task_action_open_browser)
                                    },
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }

                            if (taskState.isPaused) {
                                Button(
                                    onClick = onResume,
                                    modifier = Modifier
                                        .minimumInteractiveComponentSize()
                                        .testTag("task_card_resume_button")
                                ) {
                                    Icon(
                                        imageVector = Icons.Rounded.PlayArrow,
                                        contentDescription = null,
                                        modifier = Modifier.size(16.dp)
                                    )
                                    Spacer(modifier = Modifier.width(4.dp))
                                    Text(stringResource(R.string.task_action_resume))
                                }
                            } else if (taskState.isRunning) {
                                OutlinedButton(
                                    onClick = onPauseAndTakeOver,
                                    modifier = Modifier
                                        .minimumInteractiveComponentSize()
                                        .testTag("task_card_pause_button")
                                ) {
                                    Icon(
                                        imageVector = Icons.Rounded.Pause,
                                        contentDescription = null,
                                        modifier = Modifier.size(16.dp)
                                    )
                                    Spacer(modifier = Modifier.width(4.dp))
                                    Text(stringResource(R.string.task_action_take_over))
                                }
                            }

                            if (taskState.isRunning || taskState.needsUserAttention) {
                                IconButton(
                                    onClick = onStop,
                                    modifier = Modifier
                                        .minimumInteractiveComponentSize()
                                        .testTag("task_card_stop_button")
                                ) {
                                    Icon(
                                        imageVector = Icons.Rounded.Stop,
                                        contentDescription = stringResource(R.string.cd_stop),
                                        tint = MaterialTheme.colorScheme.error
                                    )
                                }
                            }
                        }
                    }
                    }
                }
            }
        }
    }
}

@Composable
private fun TaskPlanStagesTimeline(
    stages: List<TaskPlanStage>,
    currentSubgoal: String,
    isCompleted: Boolean,
    profileBadge: String = TaskEngineProfile.HYDROGEN_ARENA_HAIKU.badge,
    modifier: Modifier = Modifier
) {
    Surface(
        shape = RoundedCornerShape(14.dp),
        color = MaterialTheme.colorScheme.surfaceContainer,
        modifier = modifier
            .fillMaxWidth()
            .testTag("task_plan_stages_timeline")
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp)
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(bottom = 4.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = stringResource(R.string.task_plan_header),
                    style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Text(
                    text = profileBadge,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.primary
                )
            }

            stages.forEachIndexed { index, stage ->
                val isLast = index == stages.lastIndex
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(IntrinsicSize.Min),
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    // Left vertical timeline rail + status node
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        modifier = Modifier.width(20.dp)
                    ) {
                        Box(
                            modifier = Modifier.size(20.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            when (stage.status) {
                                TaskPlanStageStatus.COMPLETED -> Icon(
                                    imageVector = Icons.Rounded.CheckCircle,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.secondary,
                                    modifier = Modifier.size(16.dp)
                                )
                                TaskPlanStageStatus.ACTIVE -> CircularProgressIndicator(
                                    modifier = Modifier.size(15.dp),
                                    strokeWidth = 2.dp,
                                    color = MaterialTheme.colorScheme.primary
                                )
                                TaskPlanStageStatus.PAUSED -> Icon(
                                    imageVector = Icons.Rounded.PauseCircle,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.error,
                                    modifier = Modifier.size(16.dp)
                                )
                                TaskPlanStageStatus.PENDING -> Box(
                                    modifier = Modifier
                                        .size(10.dp)
                                        .clip(CircleShape)
                                        .border(1.5.dp, MaterialTheme.colorScheme.outline, CircleShape)
                                )
                            }
                        }

                        if (!isLast) {
                            Box(
                                modifier = Modifier
                                    .width(2.dp)
                                    .weight(1f)
                                    .fillMaxHeight()
                                    .padding(vertical = 2.dp)
                                    .background(
                                        if (stage.status == TaskPlanStageStatus.COMPLETED) {
                                            MaterialTheme.colorScheme.secondary.copy(alpha = 0.45f)
                                        } else {
                                            MaterialTheme.colorScheme.outlineVariant
                                        }
                                    )
                            )
                        }
                    }

                    // Right stage content
                    Column(
                        modifier = Modifier
                            .weight(1f)
                            .padding(bottom = if (isLast) 2.dp else 10.dp),
                        verticalArrangement = Arrangement.spacedBy(2.dp)
                    ) {
                        Text(
                            text = stage.title,
                            style = MaterialTheme.typography.bodySmall.copy(
                                fontWeight = if (stage.status == TaskPlanStageStatus.ACTIVE) {
                                    FontWeight.SemiBold
                                } else {
                                    FontWeight.Normal
                                }
                            ),
                            color = when (stage.status) {
                                TaskPlanStageStatus.ACTIVE -> MaterialTheme.colorScheme.onSurface
                                TaskPlanStageStatus.COMPLETED -> MaterialTheme.colorScheme.onSurfaceVariant
                                TaskPlanStageStatus.PAUSED -> MaterialTheme.colorScheme.error
                                TaskPlanStageStatus.PENDING -> MaterialTheme.colorScheme.onSurfaceVariant
                            }
                        )
                        val detailText = stage.detail?.takeIf { it.isNotBlank() }
                            ?: if (stage.status == TaskPlanStageStatus.ACTIVE && !isCompleted && currentSubgoal.isNotBlank()) {
                                currentSubgoal
                            } else {
                                null
                            }
                        if (!detailText.isNullOrBlank() && detailText != stage.title) {
                            Text(
                                text = detailText,
                                style = MaterialTheme.typography.labelSmall,
                                color = if (stage.status == TaskPlanStageStatus.PAUSED) {
                                    MaterialTheme.colorScheme.error
                                } else {
                                    MaterialTheme.colorScheme.primary
                                },
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                }
            }
        }
    }
}

private fun decodeBase64ImageBitmap(base64: String?): ImageBitmap? {
    if (base64.isNullOrBlank()) return null
    return runCatching {
        val clean = base64.substringAfter(",")
        val bytes = Base64.decode(clean, Base64.DEFAULT)
        val opts = BitmapFactory.Options().apply {
            inPreferredConfig = Bitmap.Config.RGB_565
        }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)?.asImageBitmap()
    }.getOrNull()
}
