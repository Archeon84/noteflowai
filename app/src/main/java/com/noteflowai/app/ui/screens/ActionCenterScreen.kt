package com.noteflowai.app.ui.screens

import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Gavel
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.noteflowai.app.data.memory.repository.CommitmentRepository
import com.noteflowai.app.data.memory.repository.ConflictRepository
import com.noteflowai.app.data.memory.repository.DecisionRepository
import com.noteflowai.app.data.memory.repository.EntityRepository
import com.noteflowai.app.data.memory.repository.MemoryRepository
import com.noteflowai.app.data.memory.repository.MemoryReviewRepository
import com.noteflowai.app.ui.components.FreshScreen
import com.noteflowai.app.ui.theme.AppSpacing
import com.noteflowai.app.viewmodel.MainViewModel

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ActionCenterScreen(
    viewModel: MainViewModel,
    initialTab: Int = 0,
    initialDecisionsConflictsSubTab: Int = 0,
    onBack: () -> Unit,
    onOpenNote: (String) -> Unit = {}
) {
    val context = LocalContext.current
    var selectedTab by rememberSaveable { mutableIntStateOf(initialTab.coerceIn(0, 2)) }
    var decisionsSubTab by rememberSaveable { mutableIntStateOf(initialDecisionsConflictsSubTab.coerceIn(0, 1)) }

    val pendingReviewCount by viewModel.pendingReviewCount.collectAsStateWithLifecycle()
    val activeCommitmentCount by viewModel.activeCommitmentCount.collectAsStateWithLifecycle()
    val pendingConflictCount by viewModel.pendingConflictCount.collectAsStateWithLifecycle()

    val reviewRepository = remember(context) { MemoryReviewRepository(context) }
    val decisionRepository = remember(context) { DecisionRepository(context) }
    val commitmentRepository = remember(context) { CommitmentRepository(context) }
    val memoryRepository = remember(context) { MemoryRepository(context) }
    val entityRepository = remember(context) { EntityRepository(context) }
    val conflictRepository = remember(context) { ConflictRepository(context) }

    val tabTitles = listOf(
        if (pendingReviewCount > 0) "Triage ($pendingReviewCount)" else "Triage",
        if (activeCommitmentCount > 0) "Commitments ($activeCommitmentCount)" else "Commitments",
        if (pendingConflictCount > 0) "Decisions · $pendingConflictCount!" else "Decisions"
    )

    FreshScreen(
        title = "Action Center",
        onBack = onBack
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
        ) {
            PrimaryTabRow(selectedTabIndex = selectedTab) {
                tabTitles.forEachIndexed { index, title ->
                    Tab(
                        selected = selectedTab == index,
                        onClick = { selectedTab = index },
                        text = { Text(title, maxLines = 1, overflow = TextOverflow.Ellipsis) }
                    )
                }
            }

            when (selectedTab) {
                0 -> MemoryInboxScreen(
                    reviewRepository = reviewRepository,
                    decisionRepository = decisionRepository,
                    commitmentRepository = commitmentRepository,
                    memoryRepository = memoryRepository,
                    entityRepository = entityRepository,
                    onBack = onBack,
                    onOpenNote = onOpenNote,
                    embedded = true,
                    modifier = Modifier.weight(1f)
                )
                1 -> CommitmentDashboardScreen(
                    commitmentRepository = commitmentRepository,
                    onBack = onBack,
                    onOpenNote = onOpenNote,
                    embedded = true,
                    modifier = Modifier.weight(1f)
                )
                2 -> Column(modifier = Modifier.weight(1f).fillMaxWidth()) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = AppSpacing.lg, vertical = AppSpacing.sm),
                        horizontalArrangement = Arrangement.spacedBy(AppSpacing.sm)
                    ) {
                        FilterChip(
                            selected = decisionsSubTab == 0,
                            onClick = { decisionsSubTab = 0 },
                            label = { Text("Decisions") },
                            leadingIcon = {
                                Icon(
                                    Icons.Default.Gavel,
                                    contentDescription = null,
                                    modifier = Modifier.size(AppSpacing.lg)
                                )
                            }
                        )
                        FilterChip(
                            selected = decisionsSubTab == 1,
                            onClick = { decisionsSubTab = 1 },
                            label = {
                                Text(
                                    if (pendingConflictCount > 0) "Conflicts ($pendingConflictCount)"
                                    else "Conflicts"
                                )
                            },
                            leadingIcon = {
                                Icon(
                                    Icons.Default.Warning,
                                    contentDescription = null,
                                    modifier = Modifier.size(AppSpacing.lg)
                                )
                            }
                        )
                    }
                    Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
                        if (decisionsSubTab == 0) {
                            DecisionTimelineScreen(
                                decisionRepository = decisionRepository,
                                onBack = onBack,
                                onOpenNote = onOpenNote,
                                embedded = true
                            )
                        } else {
                            ConflictDetectionScreen(
                                conflictRepository = conflictRepository,
                                onBack = onBack,
                                onOpenNote = onOpenNote,
                                embedded = true
                            )
                        }
                    }
                }
            }
        }
    }
}
