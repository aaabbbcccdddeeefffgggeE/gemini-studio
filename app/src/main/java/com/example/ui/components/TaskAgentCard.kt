package com.example.ui.components

import android.graphics.BitmapFactory
import android.util.Base64
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.ExpandLess
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.OpenInBrowser
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material.icons.rounded.TravelExplore
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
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
import com.example.model.TaskPoolSlot
import com.example.model.TaskPoolState

@Composable
fun TaskPoolStatusBanner(
    poolState: TaskPoolState,
    commanderThinkingLabel: String,
    onOpenWebLogin: () -> Unit,
    modifier: Modifier = Modifier
) {
    Surface(
        shape = RoundedCornerShape(16.dp),
        color = if (poolState.needsLogin) {
            MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.72f)
        } else {
            MaterialTheme.colorScheme.surfaceContainer
        },
        border = BorderStroke(
            width = 1.dp,
            color = if (poolState.needsLogin) {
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
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(
                    text = when {
                        poolState.needsLogin -> stringResource(R.string.task_pool_login_needed)
                        poolState.readyCount < 3 -> stringResource(R.string.task_pool_warming, poolState.readyCount)
                        else -> stringResource(R.string.task_pool_ready, poolState.readyCount)
                    },
                    style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.Medium),
                    color = if (poolState.needsLogin) {
                        MaterialTheme.colorScheme.onErrorContainer
                    } else {
                        MaterialTheme.colorScheme.onSurface
                    },
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )

                Row(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    PoolSlotDotChip(
                        label = "Main · $commanderThinkingLabel",
                        status = poolState.mainStatus,
                        isActiveSlot = false
                    )
                    PoolSlotDotChip(
                        label = TaskPoolSlot.LOW_1.label,
                        status = poolState.low1Status,
                        isActiveSlot = poolState.activeLowSlot == TaskPoolSlot.LOW_1
                    )
                    PoolSlotDotChip(
                        label = TaskPoolSlot.LOW_2.label,
                        status = poolState.low2Status,
                        isActiveSlot = poolState.activeLowSlot == TaskPoolSlot.LOW_2
                    )
                }
            }

            if (poolState.needsLogin) {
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
    onStop: () -> Unit,
    onDismissCompleted: () -> Unit = {},
    modifier: Modifier = Modifier
) {
    if (taskState.phase == TaskAgentPhase.IDLE) return

    var showAllSteps by remember { mutableStateOf(false) }
    val previewBitmap = remember(taskState.latestScreenshotBase64) {
        decodeBase64ImageBitmap(taskState.latestScreenshotBase64)
    }

    val phaseTitle = when (taskState.phase) {
        TaskAgentPhase.PLANNING -> stringResource(R.string.task_phase_planning)
        TaskAgentPhase.EXECUTING_STEP -> stringResource(
            R.string.task_phase_executing,
            taskState.stepCount,
            taskState.maxSteps
        )
        TaskAgentPhase.REVIEWING -> stringResource(R.string.task_phase_reviewing)
        TaskAgentPhase.PAUSED_FOR_HUMAN -> stringResource(R.string.task_phase_paused_human)
        TaskAgentPhase.PAUSED_BY_USER -> stringResource(R.string.task_phase_paused_user)
        TaskAgentPhase.COMPLETED -> stringResource(R.string.task_phase_completed)
        TaskAgentPhase.ERROR -> stringResource(R.string.task_phase_error)
        TaskAgentPhase.IDLE -> ""
    }

    Card(
        shape = RoundedCornerShape(20.dp),
        colors = CardDefaults.cardColors(
            containerColor = if (taskState.isPaused) {
                MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.4f)
            } else {
                MaterialTheme.colorScheme.surfaceContainerHigh
            }
        ),
        border = BorderStroke(
            width = 1.dp,
            color = if (taskState.isPaused) {
                MaterialTheme.colorScheme.primary
            } else {
                MaterialTheme.colorScheme.outlineVariant
            }
        ),
        modifier = modifier
            .fillMaxWidth()
            .testTag("task_agent_live_card")
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            // Header row: status spinner/icon, title, Main thinking badge & expand/dismiss
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.weight(1f)
                ) {
                    when {
                        taskState.isRunning -> CircularProgressIndicator(
                            modifier = Modifier.size(18.dp),
                            strokeWidth = 2.dp
                        )
                        taskState.phase == TaskAgentPhase.COMPLETED -> Icon(
                            imageVector = Icons.Rounded.CheckCircle,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.secondary,
                            modifier = Modifier.size(20.dp)
                        )
                        else -> Icon(
                            imageVector = Icons.Rounded.TravelExplore,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(20.dp)
                        )
                    }
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = phaseTitle,
                            style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        if (taskState.goal.isNotBlank()) {
                            Text(
                                text = taskState.goal,
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                }

                Row(verticalAlignment = Alignment.CenterVertically) {
                    Surface(
                        shape = RoundedCornerShape(999.dp),
                        color = MaterialTheme.colorScheme.surfaceContainer
                    ) {
                        Text(
                            text = "Main · ${taskState.commanderThinking.label}",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                        )
                    }
                    if (taskState.stepLogs.size > 3) {
                        IconButton(
                            onClick = { showAllSteps = !showAllSteps },
                            modifier = Modifier
                                .minimumInteractiveComponentSize()
                                .testTag("task_card_expand_steps_button")
                        ) {
                            Icon(
                                imageVector = if (showAllSteps) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore,
                                contentDescription = stringResource(R.string.task_timeline_header)
                            )
                        }
                    }
                    if (!taskState.isRunning && !taskState.isPaused) {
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

            // Plan & active subgoal block
            if (taskState.planSummary.isNotBlank() || (taskState.currentSubgoal.isNotBlank() && taskState.phase != TaskAgentPhase.COMPLETED)) {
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

            // Live Site Preview card (tappable to expand full TaskBrowser)
            if (previewBitmap != null || (taskState.currentUrl.isNotBlank() && taskState.currentUrl != "about:blank")) {
                Surface(
                    shape = RoundedCornerShape(14.dp),
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                    color = MaterialTheme.colorScheme.surfaceContainer,
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable(onClick = onOpenBrowser)
                        .testTag("task_card_live_preview")
                ) {
                    if (previewBitmap != null) {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(132.dp)
                        ) {
                            Image(
                                bitmap = previewBitmap,
                                contentDescription = stringResource(R.string.task_live_preview_cd),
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
                                                MaterialTheme.colorScheme.scrim.copy(alpha = 0.78f)
                                            )
                                        )
                                    )
                                    .padding(horizontal = 10.dp, vertical = 8.dp)
                            ) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text(
                                        text = taskState.currentUrl,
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
                    } else {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 10.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Text(
                                text = taskState.currentUrl,
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f)
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(
                                text = stringResource(R.string.task_preview_tap_to_open),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.primary
                            )
                        }
                    }
                }
            }

            if (taskState.isPaused && !taskState.pauseReason.isNullOrBlank()) {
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
                AnimatedVisibility(visible = visibleLogs.isNotEmpty()) {
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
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
                                                log.actor == "Готово" -> MaterialTheme.colorScheme.secondary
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

            // Action Controls (all touch targets >= 48dp)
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

                if (taskState.isRunning || taskState.isPaused) {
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

private fun decodeBase64ImageBitmap(base64: String?): ImageBitmap? {
    if (base64.isNullOrBlank()) return null
    return runCatching {
        val clean = base64.substringAfter(",")
        val bytes = Base64.decode(clean, Base64.DEFAULT)
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size)?.asImageBitmap()
    }.getOrNull()
}
