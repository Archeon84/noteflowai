package com.noteflowai.app.ui.screens

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibilityScope
import androidx.compose.animation.SharedTransitionScope
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowForward
import androidx.compose.material.icons.automirrored.filled.Chat
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.CalendarToday
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.DocumentScanner
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Psychology
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Settings
import androidx.core.content.ContextCompat
import com.noteflowai.app.data.calendar.CalendarMeetingReader
import com.noteflowai.app.ui.components.MeetingDossierSheet
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.noteflowai.app.data.AudioRecording
import com.noteflowai.app.data.NoteFile
import com.noteflowai.app.ui.Screen
import com.noteflowai.app.ui.components.ErrorRetryCard
import com.noteflowai.app.ui.components.HomeDashboardSkeleton
import com.noteflowai.app.ui.components.ProcessingPill
import com.noteflowai.app.ui.theme.AiAccentDark
import com.noteflowai.app.ui.theme.AiAccentLight
import com.noteflowai.app.ui.theme.AiGradientDark
import com.noteflowai.app.ui.theme.AiGradientLight
import com.noteflowai.app.ui.theme.AppRadius
import com.noteflowai.app.ui.theme.AppSpacing
import com.noteflowai.app.ui.theme.Haptics
import com.noteflowai.app.ui.theme.isLightBg
import com.noteflowai.app.viewmodel.MainViewModel
import androidx.compose.ui.res.stringResource
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.text.input.ImeAction
import com.noteflowai.app.R

@Composable
fun HomeScreen(
    viewModel: MainViewModel,
    onNavigate: (Screen) -> Unit,
    sharedTransitionScope: SharedTransitionScope? = null,
    animatedVisibilityScope: AnimatedVisibilityScope? = null
) {
    val allNotes by viewModel.savedNotes.collectAsStateWithLifecycle()
    val allRecordings by viewModel.savedRecordings.collectAsStateWithLifecycle()
    val recentNotes = remember(allNotes) { allNotes.sortedByDescending { it.lastModifiedEpoch }.take(4) }
    val recentRecordings = remember(allRecordings) { allRecordings.sortedByDescending { it.lastModifiedEpoch }.take(4) }

    val isOnlineMode by viewModel.isOnlineMode.collectAsStateWithLifecycle()
    val errorMessage by viewModel.errorMessage.collectAsStateWithLifecycle()
    val processingStatusMap by viewModel.processingStatus.collectAsStateWithLifecycle()

    // Memory feature flags — collapsed to a single counted teaser badge.
    val sourceSegmentsEnabled by viewModel.sourceSegmentsEnabled.collectAsStateWithLifecycle()
    val memoryDatabaseEnabled by viewModel.memoryDatabaseEnabled.collectAsStateWithLifecycle()
    val memoryExtractionEnabled by viewModel.memoryExtractionEnabled.collectAsStateWithLifecycle()
    val segmentIndexingEnabled by viewModel.segmentIndexingEnabled.collectAsStateWithLifecycle()
    val decisionTimelineEnabled by viewModel.decisionTimelineEnabled.collectAsStateWithLifecycle()
    val commitmentDashboardEnabled by viewModel.commitmentDashboardEnabled.collectAsStateWithLifecycle()
    val changeAnalysisEnabled by viewModel.changeAnalysisEnabled.collectAsStateWithLifecycle()
    val conflictDetectionEnabled by viewModel.conflictDetectionEnabled.collectAsStateWithLifecycle()
    val weeklyReviewEnabled by viewModel.weeklyReviewEnabled.collectAsStateWithLifecycle()
    val evaluationEnabled by viewModel.evaluationEnabled.collectAsStateWithLifecycle()
    val hasMemoryFeatures = sourceSegmentsEnabled || memoryDatabaseEnabled || memoryExtractionEnabled ||
            segmentIndexingEnabled || decisionTimelineEnabled || commitmentDashboardEnabled ||
            changeAnalysisEnabled || conflictDetectionEnabled || weeklyReviewEnabled ||
            evaluationEnabled

    var isActivityLoading by remember { mutableStateOf(true) }
    var notesEmitted by remember { mutableStateOf(false) }
    var recEmitted by remember { mutableStateOf(false) }
    LaunchedEffect(allNotes) { notesEmitted = true }
    LaunchedEffect(allRecordings) { recEmitted = true }
    LaunchedEffect(notesEmitted, recEmitted, errorMessage) {
        if ((notesEmitted && recEmitted) || errorMessage.isNotEmpty()) {
            isActivityLoading = false
        }
    }

    val scrollState = rememberScrollState()

    var searchText by remember { mutableStateOf("") }
    val isDark = !isLightBg(MaterialTheme.colorScheme.background)
    val gradient = if (isDark) AiGradientDark else AiGradientLight
    val accent = if (isDark) AiAccentDark else AiAccentLight

    Column(
        modifier = Modifier
            .fillMaxSize()
            .windowInsetsPadding(WindowInsets.statusBars)
            .verticalScroll(scrollState)
            .padding(horizontal = AppSpacing.lg)
            .padding(top = AppSpacing.lg, bottom = AppSpacing.xxxl),
        horizontalAlignment = Alignment.Start,
        verticalArrangement = Arrangement.Top
    ) {
        // Quiet Intelligence: small greeting label + ink headline (gradient reserved for AI moments)
        Text(
            text = stringResource(R.string.home_greeting),
            style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.55f)
        )
        Spacer(modifier = Modifier.height(AppSpacing.xs))
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
            Text(
                text = stringResource(R.string.home_title),
                style = MaterialTheme.typography.displayMedium.copy(brush = Brush.horizontalGradient(gradient)),
                modifier = Modifier.weight(1f)
            )
            Surface(
                color = MaterialTheme.colorScheme.surfaceVariant,
                shape = RoundedCornerShape(AppRadius.small)
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = AppSpacing.md, vertical = AppSpacing.xs),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Surface(
                        shape = CircleShape,
                        color = if (isOnlineMode) accent else MaterialTheme.colorScheme.outline,
                        modifier = Modifier.size(8.dp)
                    ) {}
                    Spacer(modifier = Modifier.width(AppSpacing.xs))
                    Text(
                        text = if (isOnlineMode) stringResource(R.string.home_online_badge) else stringResource(R.string.home_offline_badge),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.7f)
                    )
                }
            }
            IconButton(
                onClick = { onNavigate(Screen.SETTINGS) },
                modifier = Modifier.size(48.dp)
            ) {
                Icon(
                    Icons.Default.Settings,
                    contentDescription = stringResource(R.string.nav_desc_settings),
                    tint = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f)
                )
            }
        }
        Spacer(modifier = Modifier.height(AppSpacing.xl))

        // Hero command: explicit Search Notes vs Ask AI toggle
        var heroAskAiMode by remember { mutableStateOf(false) }
        val morningBrief by viewModel.morningBriefSummary.collectAsStateWithLifecycle()
        val homeContext = androidx.compose.ui.platform.LocalContext.current
        LaunchedEffect(hasMemoryFeatures) {
            if (hasMemoryFeatures) viewModel.refreshMorningBrief()
        }

        Row(horizontalArrangement = Arrangement.spacedBy(AppSpacing.xs)) {
            FilterChip(
                selected = !heroAskAiMode,
                onClick = { heroAskAiMode = false },
                label = { Text("Search Notes", style = MaterialTheme.typography.labelSmall) },
                leadingIcon = { Icon(Icons.Default.Search, contentDescription = null, modifier = Modifier.size(14.dp)) }
            )
            FilterChip(
                selected = heroAskAiMode,
                onClick = { heroAskAiMode = true },
                label = { Text("Ask AI", style = MaterialTheme.typography.labelSmall) },
                leadingIcon = { Icon(Icons.Default.AutoAwesome, contentDescription = null, modifier = Modifier.size(14.dp)) }
            )
        }
        Spacer(modifier = Modifier.height(AppSpacing.xs))
        OutlinedTextField(
            value = searchText,
            onValueChange = { searchText = it },
            placeholder = {
                Text(
                    if (heroAskAiMode) "Ask your notes anything..." else stringResource(R.string.home_hero_hint),
                    style = MaterialTheme.typography.titleMedium
                )
            },
            leadingIcon = {
                Icon(
                    if (heroAskAiMode) Icons.Default.AutoAwesome else Icons.Default.Search,
                    contentDescription = stringResource(R.string.home_search_hint),
                    tint = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.55f)
                )
            },
            singleLine = true,
            shape = RoundedCornerShape(AppRadius.medium),
            colors = OutlinedTextFieldDefaults.colors(
                focusedBorderColor = Color.Transparent,
                unfocusedBorderColor = Color.Transparent,
                focusedContainerColor = MaterialTheme.colorScheme.surfaceVariant,
                unfocusedContainerColor = MaterialTheme.colorScheme.surfaceVariant
            ),
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
            keyboardActions = KeyboardActions(onSearch = {
                val query = searchText.trim()
                if (heroAskAiMode && query.isNotBlank()) {
                    searchText = ""
                    onNavigate(Screen.CHAT)
                    viewModel.sendChatMessage(query)
                } else {
                    viewModel.setSearchQuery(query)
                    onNavigate(Screen.NOTES)
                }
            }),
            modifier = Modifier.fillMaxWidth()
        )
        Spacer(modifier = Modifier.height(AppSpacing.xs))
        Text(
            text = stringResource(R.string.home_hero_caption),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.55f),
            modifier = Modifier.padding(start = AppSpacing.xs)
        )
        Spacer(modifier = Modifier.height(AppSpacing.xl))

        // Quick actions — quieter, single-line row
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(AppSpacing.sm)) {
            QuickAction(
                icon = Icons.Default.Mic,
                label = stringResource(R.string.nav_label_record),
                onClick = {
                    onNavigate(Screen.RECORD)
                    val granted = androidx.core.content.ContextCompat.checkSelfPermission(
                        homeContext,
                        android.Manifest.permission.RECORD_AUDIO
                    ) == android.content.pm.PackageManager.PERMISSION_GRANTED
                    if (granted) viewModel.startRecording()
                },
                modifier = Modifier.weight(1f)
            )
            QuickAction(
                icon = Icons.Default.Add,
                label = stringResource(R.string.notes_new_note_dialog_title),
                onClick = {
                    onNavigate(Screen.NOTES)
                    viewModel.showNewNoteDialog()
                },
                modifier = Modifier.weight(1f)
            )
            QuickAction(
                icon = Icons.Default.DocumentScanner,
                label = stringResource(R.string.nav_label_scan),
                onClick = { onNavigate(Screen.SCAN) },
                modifier = Modifier.weight(1f)
            )
            QuickAction(
                icon = Icons.AutoMirrored.Filled.Chat,
                label = stringResource(R.string.nav_label_chat),
                onClick = { onNavigate(Screen.CHAT) },
                modifier = Modifier.weight(1f)
            )
        }
        Spacer(modifier = Modifier.height(AppSpacing.xl))

        // Today's Executive Morning Brief card
        if (hasMemoryFeatures) {
            val upcomingMeetings by viewModel.upcomingMeetings.collectAsStateWithLifecycle()
            val selectedMeetingDossier by viewModel.selectedMeetingDossier.collectAsStateWithLifecycle()
            val isLoadingDossier by viewModel.isLoadingDossier.collectAsStateWithLifecycle()
            var hasCalendarPermission by remember {
                mutableStateOf(CalendarMeetingReader.hasCalendarPermission(homeContext))
            }
            var dismissedCalendarPrompt by remember { mutableStateOf(false) }
            val calendarPermissionLauncher = rememberLauncherForActivityResult(
                ActivityResultContracts.RequestPermission()
            ) { granted ->
                hasCalendarPermission = granted
                if (granted) viewModel.refreshUpcomingMeetings()
            }
            LaunchedEffect(hasCalendarPermission) {
                if (hasCalendarPermission) viewModel.refreshUpcomingMeetings()
            }

            Surface(
                shape = RoundedCornerShape(AppRadius.large),
                color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.padding(AppSpacing.md)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "Today's Brief",
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.Bold
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(AppSpacing.xs)) {
                            TextButton(onClick = { onNavigate(Screen.ACTION_CENTER) }) {
                                Text("Action Center", style = MaterialTheme.typography.labelSmall)
                            }
                            TextButton(onClick = { onNavigate(Screen.DIGEST) }) {
                                Text("Open Digest", style = MaterialTheme.typography.labelSmall)
                            }
                        }
                    }
                    val allClear = morningBrief.overdueCount == 0 &&
                        morningBrief.dueTodayCount == 0 &&
                        morningBrief.waitingOnOthersCount == 0 &&
                        morningBrief.pendingConflictsCount == 0 &&
                        morningBrief.pendingReviewCount == 0
                    if (allClear) {
                        Text(
                            text = "All clear for today — no overdue items or open conflicts.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.7f)
                        )
                    } else {
                        androidx.compose.foundation.lazy.LazyRow(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(AppSpacing.xs)
                        ) {
                            if (morningBrief.overdueCount > 0) {
                                item {
                                    AssistChip(
                                        onClick = { onNavigate(Screen.COMMITMENT_DASHBOARD) },
                                        label = { Text("${morningBrief.overdueCount} Overdue", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.error) }
                                    )
                                }
                            }
                            if (morningBrief.dueTodayCount > 0) {
                                item {
                                    AssistChip(
                                        onClick = { onNavigate(Screen.COMMITMENT_DASHBOARD) },
                                        label = { Text("${morningBrief.dueTodayCount} Today", style = MaterialTheme.typography.labelSmall) }
                                    )
                                }
                            }
                            if (morningBrief.waitingOnOthersCount > 0) {
                                item {
                                    AssistChip(
                                        onClick = { onNavigate(Screen.COMMITMENT_DASHBOARD) },
                                        label = { Text("${morningBrief.waitingOnOthersCount} Waiting", style = MaterialTheme.typography.labelSmall) }
                                    )
                                }
                            }
                            if (morningBrief.pendingConflictsCount > 0) {
                                item {
                                    AssistChip(
                                        onClick = { onNavigate(Screen.CONFLICT_DETECTION) },
                                        label = { Text("${morningBrief.pendingConflictsCount} Conflicts", style = MaterialTheme.typography.labelSmall) }
                                    )
                                }
                            }
                            if (morningBrief.pendingReviewCount > 0) {
                                item {
                                    AssistChip(
                                        onClick = { onNavigate(Screen.ACTION_CENTER) },
                                        label = { Text("${morningBrief.pendingReviewCount} Triage", style = MaterialTheme.typography.labelSmall) }
                                    )
                                }
                            }
                        }
                    }
                }
            }
            Spacer(modifier = Modifier.height(AppSpacing.sm))

            // Track 3A: Pre-Meeting Dossier card (graceful opt-in)
            if (hasCalendarPermission && upcomingMeetings.isNotEmpty()) {
                val timeFmt = remember { SimpleDateFormat("HH:mm", Locale.getDefault()) }
                val next = upcomingMeetings.first()
                Surface(
                    shape = RoundedCornerShape(AppRadius.large),
                    color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.45f),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(modifier = Modifier.padding(AppSpacing.md)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Icon(
                                Icons.Default.CalendarToday,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.size(18.dp)
                            )
                            Spacer(modifier = Modifier.width(AppSpacing.sm))
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = "Up Next · ${timeFmt.format(Date(next.startEpochMs))}",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.primary,
                                    fontWeight = FontWeight.SemiBold
                                )
                                Text(
                                    text = next.title,
                                    style = MaterialTheme.typography.titleSmall,
                                    fontWeight = FontWeight.SemiBold,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                val extraCount = if (upcomingMeetings.size > 1) " · +${upcomingMeetings.size - 1} more" else ""
                                Text(
                                    text = "${next.attendees.size} attendee${if (next.attendees.size == 1) "" else "s"}$extraCount",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.65f)
                                )
                            }
                            TextButton(
                                onClick = { viewModel.openMeetingDossier(next) },
                                enabled = !isLoadingDossier
                            ) {
                                Text(if (isLoadingDossier) "Loading..." else "1-Tap Brief", style = MaterialTheme.typography.labelSmall)
                            }
                            IconButton(
                                onClick = {
                                    onNavigate(Screen.RECORD)
                                    val granted = ContextCompat.checkSelfPermission(
                                        homeContext,
                                        Manifest.permission.RECORD_AUDIO
                                    ) == PackageManager.PERMISSION_GRANTED
                                    if (granted) viewModel.startRecording()
                                },
                                modifier = Modifier.size(36.dp)
                            ) {
                                Icon(
                                    Icons.Default.Mic,
                                    contentDescription = "Record Meeting",
                                    tint = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.size(18.dp)
                                )
                            }
                        }
                        if (upcomingMeetings.size > 1) {
                            Spacer(modifier = Modifier.height(AppSpacing.xs))
                            LazyRow(horizontalArrangement = Arrangement.spacedBy(AppSpacing.xs)) {
                                items(upcomingMeetings.drop(1).take(2), key = { "${it.eventId}_${it.startEpochMs}" }) { meeting ->
                                    AssistChip(
                                        onClick = { viewModel.openMeetingDossier(meeting) },
                                        label = {
                                            Text(
                                                "${timeFmt.format(Date(meeting.startEpochMs))} ${meeting.title}",
                                                style = MaterialTheme.typography.labelSmall,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis
                                            )
                                        }
                                    )
                                }
                            }
                        }
                    }
                }
                Spacer(modifier = Modifier.height(AppSpacing.sm))
            } else if (!hasCalendarPermission && !dismissedCalendarPrompt) {
                Surface(
                    shape = RoundedCornerShape(AppRadius.medium),
                    color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.35f),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = AppSpacing.md, vertical = AppSpacing.xs),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(
                            Icons.Default.CalendarToday,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(16.dp)
                        )
                        Spacer(modifier = Modifier.width(AppSpacing.sm))
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "Pre-Meeting Dossier",
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = FontWeight.SemiBold
                            )
                            Text(
                                text = "1-tap offline brief before meetings",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f)
                            )
                        }
                        TextButton(onClick = { calendarPermissionLauncher.launch(Manifest.permission.READ_CALENDAR) }) {
                            Text("Connect", style = MaterialTheme.typography.labelSmall)
                        }
                        IconButton(
                            onClick = { dismissedCalendarPrompt = true },
                            modifier = Modifier.size(32.dp)
                        ) {
                            Icon(
                                Icons.Default.Close,
                                contentDescription = "Dismiss",
                                modifier = Modifier.size(16.dp),
                                tint = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.5f)
                            )
                        }
                    }
                }
                Spacer(modifier = Modifier.height(AppSpacing.sm))
            }

            selectedMeetingDossier?.let { dossier ->
                MeetingDossierSheet(
                    dossier = dossier,
                    onDismiss = { viewModel.dismissMeetingDossier() },
                    onOpenNote = { fileName ->
                        viewModel.dismissMeetingDossier()
                        viewModel.selectNoteByFileName(fileName)
                        onNavigate(Screen.NOTE_DETAIL)
                    },
                    onStartRecording = {
                        viewModel.dismissMeetingDossier()
                        onNavigate(Screen.RECORD)
                        val granted = ContextCompat.checkSelfPermission(
                            homeContext,
                            Manifest.permission.RECORD_AUDIO
                        ) == PackageManager.PERMISSION_GRANTED
                        if (granted) viewModel.startRecording()
                    },
                    onOpenActionCenter = {
                        viewModel.dismissMeetingDossier()
                        onNavigate(Screen.ACTION_CENTER)
                    }
                )
            }

            Spacer(modifier = Modifier.height(AppSpacing.xs))

            Surface(
                onClick = { onNavigate(Screen.MEMORY) },
                shape = RoundedCornerShape(AppRadius.large),
                color = Color.Transparent,
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(
                    modifier = Modifier.padding(vertical = AppSpacing.sm),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Surface(
                        shape = CircleShape,
                        color = MaterialTheme.colorScheme.surfaceVariant,
                        modifier = Modifier.size(36.dp)
                    ) {
                        Box(contentAlignment = Alignment.Center, modifier = Modifier.fillMaxSize()) {
                            Icon(Icons.Default.Psychology, contentDescription = stringResource(R.string.home_memory_teaser), tint = MaterialTheme.colorScheme.onSurface, modifier = Modifier.size(18.dp))
                        }
                    }
                    Spacer(modifier = Modifier.width(AppSpacing.md))
                    Column(modifier = Modifier.weight(1f)) {
                        Text(stringResource(R.string.home_memory_teaser), style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                        Text(
                            stringResource(R.string.home_memory_teaser_desc),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f)
                        )
                    }
                    Icon(
                        Icons.AutoMirrored.Filled.ArrowForward,
                        contentDescription = stringResource(R.string.common_forward),
                        tint = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.4f),
                        modifier = Modifier.size(16.dp)
                    )
                }
            }
            HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.5f), thickness = 0.5.dp)
            Spacer(modifier = Modifier.height(AppSpacing.lg))
        }

        // Recent activity
        if (errorMessage.isNotEmpty()) {
            ErrorRetryCard(
                message = errorMessage,
                onRetry = {
                    isActivityLoading = true
                    viewModel.clearError()
                    viewModel.refreshData()
                },
                modifier = Modifier.fillMaxWidth()
            )
            Spacer(modifier = Modifier.height(AppSpacing.xs * 2))
        } else if (isActivityLoading) {
            HomeDashboardSkeleton(modifier = Modifier.fillMaxWidth())
            Spacer(modifier = Modifier.height(AppSpacing.xs * 2))
        } else if (recentNotes.isNotEmpty() || recentRecordings.isNotEmpty()) {
            Text(stringResource(R.string.home_recent), style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f), modifier = Modifier.fillMaxWidth())
            Spacer(modifier = Modifier.height(AppSpacing.md))

            if (recentNotes.isNotEmpty()) {
                Text(stringResource(R.string.home_recent_notes), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.5f), modifier = Modifier.padding(start = AppSpacing.xs))
                Spacer(modifier = Modifier.height(AppSpacing.xs))
                LazyRow(
                    horizontalArrangement = Arrangement.spacedBy(AppSpacing.md),
                    contentPadding = PaddingValues(end = 4.dp)
                ) {
                    items(recentNotes, key = { it.fileName }) { note ->
                        RecentNoteCard(
                            note = note,
                            onClick = {
                                viewModel.selectNoteByFileName(note.fileName)
                                onNavigate(Screen.NOTE_DETAIL)
                            },
                            modifier = Modifier.widthIn(min = 220.dp, max = 280.dp),
                            status = processingStatusMap[note.fileName],
                            sharedTransitionScope = sharedTransitionScope,
                            animatedVisibilityScope = animatedVisibilityScope
                        )
                    }
                }
                Spacer(modifier = Modifier.height(AppSpacing.lg))
            }

            if (recentRecordings.isNotEmpty()) {
                Text(stringResource(R.string.home_recent_recordings), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.5f), modifier = Modifier.padding(start = AppSpacing.xs))
                Spacer(modifier = Modifier.height(AppSpacing.xs))
                LazyRow(
                    horizontalArrangement = Arrangement.spacedBy(AppSpacing.md),
                    contentPadding = PaddingValues(end = 4.dp)
                ) {
                    items(recentRecordings, key = { it.fileName }) { rec ->
                        RecentRecordingCard(
                            recording = rec,
                            onClick = {
                                onNavigate(Screen.RECORD)
                                viewModel.playRecording(rec)
                            },
                            modifier = Modifier.widthIn(min = 200.dp, max = 260.dp)
                        )
                    }
                }
            }
            Spacer(modifier = Modifier.height(AppSpacing.xs * 2))
        } else if (!isActivityLoading) {
                com.noteflowai.app.ui.components.EmptyState(
                    icon = Icons.Default.History,
                    title = stringResource(R.string.home_recent_empty_title),
                    message = stringResource(R.string.home_recent_empty_message),
                    modifier = Modifier.fillMaxWidth().padding(vertical = AppSpacing.lg),
                    illustration = { com.noteflowai.app.ui.components.RecordingsIllustration() }
                ) {
                    Button(onClick = { onNavigate(Screen.RECORD) }) {
                        Icon(Icons.Default.Mic, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(AppSpacing.sm))
                        Text(stringResource(R.string.home_recent_empty_action))
                    }
                }
                Spacer(modifier = Modifier.height(AppSpacing.xs * 2))
            }

        Spacer(modifier = Modifier.height(40.dp))
    }
}

@Composable
fun QuickAction(
    icon: ImageVector,
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    Surface(
        onClick = {
            Haptics.tap(context)
            onClick()
        },
        shape = RoundedCornerShape(AppRadius.large),
        color = Color.Transparent,
        modifier = modifier.padding(vertical = AppSpacing.xs)
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            modifier = Modifier.padding(AppSpacing.xs)
        ) {
            Surface(
                shape = CircleShape,
                color = MaterialTheme.colorScheme.surfaceVariant,
                modifier = Modifier.size(48.dp)
            ) {
                Box(contentAlignment = Alignment.Center, modifier = Modifier.fillMaxSize()) {
                    Icon(icon, contentDescription = label, tint = MaterialTheme.colorScheme.onSurface, modifier = Modifier.size(22.dp))
                }
            }
            Spacer(modifier = Modifier.height(AppSpacing.sm))
            Text(label, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.7f), maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

@Composable
fun RecentNoteCard(
    note: NoteFile,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    status: com.noteflowai.app.data.memory.model.StatusUiModel? = null,
    sharedTransitionScope: SharedTransitionScope? = null,
    animatedVisibilityScope: AnimatedVisibilityScope? = null
) {
    Card(
        modifier = modifier
            .clip(RoundedCornerShape(AppRadius.large))
            .clickable(onClick = onClick),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)
    ) {
        Column(modifier = Modifier.padding(AppSpacing.md)) {
            Text(
                text = note.preview.ifBlank { note.fileName },
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.let { mod ->
                    if (sharedTransitionScope != null && animatedVisibilityScope != null) {
                        with(sharedTransitionScope) {
                            mod.sharedElement(
                                sharedContentState = rememberSharedContentState(key = "note-title-${note.fileName}"),
                                animatedVisibilityScope = animatedVisibilityScope
                            )
                        }
                    } else mod
                }
            )
            Spacer(modifier = Modifier.height(AppSpacing.sm))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Surface(
                    color = MaterialTheme.colorScheme.primary.copy(alpha = 0.15f),
                    shape = RoundedCornerShape(AppRadius.small)
                ) {
                    Text(
                        text = note.category,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.padding(horizontal = AppSpacing.sm, vertical = 2.dp)
                    )
                }
                Spacer(modifier = Modifier.width(AppSpacing.sm))
                Text(
                    text = note.lastModified,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.5f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
            }
            status?.let {
                if (it.status != com.noteflowai.app.data.memory.model.UserFacingStatus.READY) {
                    Spacer(modifier = Modifier.height(AppSpacing.xs))
                    ProcessingPill(status = it)
                }
            }
        }
    }
}

@Composable
fun RecentRecordingCard(
    recording: AudioRecording,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    Card(
        modifier = modifier
            .clip(RoundedCornerShape(AppRadius.large))
            .clickable(onClick = onClick),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer)
    ) {
        Row(modifier = Modifier.padding(AppSpacing.md), verticalAlignment = Alignment.CenterVertically) {
            Surface(
                shape = CircleShape,
                color = MaterialTheme.colorScheme.primaryContainer,
                modifier = Modifier.size(40.dp)
            ) {
                Box(contentAlignment = Alignment.Center, modifier = Modifier.fillMaxSize()) {
                    Icon(Icons.Default.PlayArrow, contentDescription = stringResource(R.string.home_recent_recordings), tint = MaterialTheme.colorScheme.onPrimaryContainer, modifier = Modifier.size(22.dp))
                }
            }
            Spacer(modifier = Modifier.width(AppSpacing.md))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = recording.fileName,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Spacer(modifier = Modifier.height(AppSpacing.sm))
                Text(
                    text = formatDuration(recording.durationSeconds),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f)
                )
            }
        }
    }
}

private fun formatDuration(seconds: Int): String {
    val m = seconds / 60
    val s = seconds % 60
    return if (m > 0) "${m}m ${s}s" else "${s}s"
}
