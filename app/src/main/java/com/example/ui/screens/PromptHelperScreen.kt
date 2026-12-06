package com.example.ui.screens

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Send
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.ExpandLess
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.Slideshow
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.model.PromptTemplate
import com.example.model.StudioCatalog

@Composable
fun PromptHelperScreen(
    draft: String,
    onDraftChange: (String) -> Unit,
    onWrapDraft: (prefix: String, suffix: String) -> Unit,
    onApplyTemplate: (String) -> Unit,
    onInjectIntoStudio: (String) -> Unit,
    onCopyPrompt: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    val approxTokens = if (draft.isBlank()) 0 else (draft.length / 4).coerceAtLeast(1)

    Box(
        modifier = modifier.fillMaxSize(),
        contentAlignment = Alignment.TopCenter
    ) {
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .widthIn(max = 820.dp),
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 16.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            item {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.Top
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = stringResource(R.string.prompts_header),
                            style = MaterialTheme.typography.headlineSmall
                        )
                        Spacer(modifier = Modifier.height(4.dp))
                        Text(
                            text = stringResource(R.string.prompts_subheader),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Surface(
                        shape = RoundedCornerShape(999.dp),
                        color = MaterialTheme.colorScheme.secondaryContainer
                    ) {
                        Text(
                            text = "~$approxTokens tok · ${draft.length} ch",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSecondaryContainer,
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp)
                        )
                    }
                }
            }

            item {
                OutlinedTextField(
                    value = draft,
                    onValueChange = onDraftChange,
                    label = { Text(stringResource(R.string.prompt_input_label)) },
                    placeholder = { Text(stringResource(R.string.prompt_input_placeholder)) },
                    minLines = 6,
                    maxLines = 12,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("prompt_draft_input")
                )
            }

            item {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        text = stringResource(R.string.wrappers_header),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    LazyRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        items(StudioCatalog.wrappers, key = { it.id }) { wrapper ->
                            AssistChip(
                                onClick = { onWrapDraft(wrapper.prefix, wrapper.suffix) },
                                label = {
                                    Text(
                                        text = wrapper.label,
                                        style = MaterialTheme.typography.labelSmall
                                    )
                                },
                                modifier = Modifier.testTag("wrapper_chip_${wrapper.id}")
                            )
                        }
                    }
                }
            }

            item {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Button(
                        onClick = { onInjectIntoStudio(draft) },
                        enabled = draft.isNotBlank(),
                        modifier = Modifier
                            .weight(1f)
                            .testTag("inject_prompt_button")
                    ) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Rounded.Send,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(modifier = Modifier.size(6.dp))
                        Text(stringResource(R.string.action_inject_prompt))
                    }

                    FilledTonalButton(
                        onClick = { onCopyPrompt(draft) },
                        enabled = draft.isNotBlank(),
                        modifier = Modifier.testTag("copy_prompt_button")
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.ContentCopy,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(modifier = Modifier.size(6.dp))
                        Text(stringResource(R.string.action_copy_prompt))
                    }

                    IconButton(
                        onClick = { onDraftChange("") },
                        enabled = draft.isNotEmpty(),
                        modifier = Modifier.testTag("clear_prompt_button")
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.DeleteOutline,
                            contentDescription = stringResource(R.string.action_clear_prompt)
                        )
                    }
                }
            }

            item {
                PresentationPromptConstructorCard(
                    onBuildToDraft = { prompt -> onApplyTemplate(prompt) },
                    onBuildAndInject = { prompt ->
                        onApplyTemplate(prompt)
                        onInjectIntoStudio(prompt)
                    }
                )
            }

            item {
                Spacer(modifier = Modifier.height(4.dp))
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Icon(
                        imageVector = Icons.Rounded.AutoAwesome,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(18.dp)
                    )
                    Text(
                        text = stringResource(R.string.templates_header),
                        style = MaterialTheme.typography.titleMedium
                    )
                }
            }

            items(StudioCatalog.templates, key = { it.id }) { template ->
                TemplateCard(
                    template = template,
                    onSelect = { onApplyTemplate(template.content) }
                )
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun PresentationPromptConstructorCard(
    onBuildToDraft: (String) -> Unit,
    onBuildAndInject: (String) -> Unit
) {
    var expanded by rememberSaveable { mutableStateOf(true) }
    var topic by rememberSaveable { mutableStateOf("") }
    var slideCount by rememberSaveable { mutableIntStateOf(7) }
    var selectedThemeId by rememberSaveable { mutableStateOf(StudioCatalog.slideThemePresets.first().id) }
    var selectedTone by rememberSaveable { mutableStateOf(StudioCatalog.slideTonePresets.first()) }
    var includeWikiPhotos by rememberSaveable { mutableStateOf(true) }
    var includeTwoColumns by rememberSaveable { mutableStateOf(true) }
    var includeSpeakerNotes by rememberSaveable { mutableStateOf(true) }

    val selectedTheme = StudioCatalog.slideThemePresets.firstOrNull { it.id == selectedThemeId }
        ?: StudioCatalog.slideThemePresets.first()

    fun assemblePrompt(): String = StudioCatalog.buildPresentationPrompt(
        topic = topic,
        slideCount = slideCount,
        theme = selectedTheme,
        tone = selectedTone,
        includeWikiPhotos = includeWikiPhotos,
        includeTwoColumns = includeTwoColumns,
        includeSpeakerNotes = includeSpeakerNotes
    )

    ElevatedCard(
        shape = MaterialTheme.shapes.large,
        colors = CardDefaults.elevatedCardColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainerHigh
        ),
        modifier = Modifier
            .fillMaxWidth()
            .testTag("presentation_builder_card")
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Surface(
                    shape = CircleShape,
                    color = MaterialTheme.colorScheme.primaryContainer,
                    modifier = Modifier.size(38.dp)
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(
                            imageVector = Icons.Rounded.Slideshow,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onPrimaryContainer,
                            modifier = Modifier.size(20.dp)
                        )
                    }
                }
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = stringResource(R.string.slide_builder_title),
                        style = MaterialTheme.typography.titleMedium
                    )
                    Text(
                        text = stringResource(R.string.slide_builder_subtitle),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                IconButton(
                    onClick = { expanded = !expanded },
                    modifier = Modifier.testTag("toggle_slide_builder_button")
                ) {
                    Icon(
                        imageVector = if (expanded) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore,
                        contentDescription = stringResource(R.string.slide_builder_title)
                    )
                }
            }

            AnimatedVisibility(visible = expanded) {
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

                    OutlinedTextField(
                        value = topic,
                        onValueChange = { topic = it },
                        label = { Text(stringResource(R.string.slide_topic_label)) },
                        placeholder = { Text(stringResource(R.string.slide_topic_placeholder)) },
                        singleLine = true,
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("slide_builder_topic_input")
                    )

                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(
                            text = stringResource(R.string.slide_count_label),
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            StudioCatalog.slideCountOptions.forEach { count ->
                                FilterChip(
                                    selected = slideCount == count,
                                    onClick = { slideCount = count },
                                    label = { Text("$count сл.") },
                                    modifier = Modifier.testTag("slide_count_$count")
                                )
                            }
                        }
                    }

                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(
                            text = stringResource(R.string.slide_theme_label),
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            StudioCatalog.slideThemePresets.forEach { preset ->
                                val bgColor = parseHexComposeColor(preset.bgHex, Color(0xFF0F172A))
                                val accentColor = parseHexComposeColor(preset.accentHex, Color(0xFF38BDF8))
                                FilterChip(
                                    selected = selectedThemeId == preset.id,
                                    onClick = { selectedThemeId = preset.id },
                                    leadingIcon = {
                                        Box(
                                            modifier = Modifier
                                                .size(16.dp)
                                                .clip(CircleShape)
                                                .background(bgColor)
                                                .border(2.dp, accentColor, CircleShape)
                                        )
                                    },
                                    label = { Text(preset.label) },
                                    modifier = Modifier.testTag("slide_theme_${preset.id}")
                                )
                            }
                        }
                    }

                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(
                            text = stringResource(R.string.slide_tone_label),
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            StudioCatalog.slideTonePresets.forEach { tone ->
                                FilterChip(
                                    selected = selectedTone == tone,
                                    onClick = { selectedTone = tone },
                                    label = { Text(tone) },
                                    modifier = Modifier.testTag("slide_tone_$tone")
                                )
                            }
                        }
                    }

                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        FilterChip(
                            selected = includeWikiPhotos,
                            onClick = { includeWikiPhotos = !includeWikiPhotos },
                            leadingIcon = if (includeWikiPhotos) {
                                { Icon(Icons.Rounded.Check, contentDescription = null, modifier = Modifier.size(16.dp)) }
                            } else null,
                            label = { Text(stringResource(R.string.slide_opt_wiki)) },
                            modifier = Modifier.testTag("slide_opt_wiki_chip")
                        )
                        FilterChip(
                            selected = includeTwoColumns,
                            onClick = { includeTwoColumns = !includeTwoColumns },
                            leadingIcon = if (includeTwoColumns) {
                                { Icon(Icons.Rounded.Check, contentDescription = null, modifier = Modifier.size(16.dp)) }
                            } else null,
                            label = { Text(stringResource(R.string.slide_opt_two_col)) },
                            modifier = Modifier.testTag("slide_opt_twocol_chip")
                        )
                        FilterChip(
                            selected = includeSpeakerNotes,
                            onClick = { includeSpeakerNotes = !includeSpeakerNotes },
                            leadingIcon = if (includeSpeakerNotes) {
                                { Icon(Icons.Rounded.Check, contentDescription = null, modifier = Modifier.size(16.dp)) }
                            } else null,
                            label = { Text(stringResource(R.string.slide_opt_notes)) },
                            modifier = Modifier.testTag("slide_opt_notes_chip")
                        )
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        FilledTonalButton(
                            onClick = { onBuildToDraft(assemblePrompt()) },
                            modifier = Modifier
                                .weight(1f)
                                .testTag("slide_builder_to_draft_button")
                        ) {
                            Text(stringResource(R.string.action_build_to_draft))
                        }
                        Button(
                            onClick = { onBuildAndInject(assemblePrompt()) },
                            modifier = Modifier
                                .weight(1f)
                                .testTag("slide_builder_send_button")
                        ) {
                            Icon(
                                imageVector = Icons.AutoMirrored.Rounded.Send,
                                contentDescription = null,
                                modifier = Modifier.size(16.dp)
                            )
                            Spacer(modifier = Modifier.size(6.dp))
                            Text(stringResource(R.string.action_build_and_send))
                        }
                    }
                }
            }
        }
    }
}

private fun parseHexComposeColor(hex: String, fallback: Color): Color {
    val clean = hex.trim().removePrefix("#")
    return if (clean.length == 6) {
        runCatching { Color(("FF$clean").toLong(16)) }.getOrDefault(fallback)
    } else {
        fallback
    }
}

@Composable
private fun TemplateCard(
    template: PromptTemplate,
    onSelect: () -> Unit
) {
    Card(
        onClick = onSelect,
        shape = MaterialTheme.shapes.medium,
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainer
        ),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        modifier = Modifier
            .fillMaxWidth()
            .testTag("template_card_${template.id}")
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = template.title,
                    style = MaterialTheme.typography.titleMedium,
                    modifier = Modifier.weight(1f)
                )
                Surface(
                    shape = RoundedCornerShape(6.dp),
                    color = MaterialTheme.colorScheme.tertiaryContainer
                ) {
                    Text(
                        text = template.category,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onTertiaryContainer,
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp)
                    )
                }
            }
            Text(
                text = template.description,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}
