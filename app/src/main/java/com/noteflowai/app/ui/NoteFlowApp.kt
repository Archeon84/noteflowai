package com.noteflowai.app.ui

import android.Manifest
import android.os.Build
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.*
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.core.Spring
import androidx.compose.animation.AnimatedVisibilityScope
import androidx.compose.animation.SharedTransitionLayout
import androidx.compose.animation.SharedTransitionScope
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.VerticalDivider
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.*
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.compose.material3.windowsizeclass.ExperimentalMaterial3WindowSizeClassApi
import androidx.compose.material3.windowsizeclass.calculateWindowSizeClass
import androidx.compose.material3.windowsizeclass.WindowWidthSizeClass
import com.noteflowai.app.MainActivity
import com.noteflowai.app.R
import com.noteflowai.app.ui.screens.*
import com.noteflowai.app.ui.screens.chat.ChatScreen
import com.noteflowai.app.ui.screens.KnowledgeGraphScreen
import com.noteflowai.app.ui.components.OmniCaptureSheet
import androidx.compose.ui.platform.LocalLayoutDirection
import com.noteflowai.app.ui.theme.LocalNavigationMode
import com.noteflowai.app.ui.theme.rememberNavigationMode
import com.noteflowai.app.ui.theme.computeIsReducedMotionEnabled
import com.noteflowai.app.ui.theme.isReducedMotionEnabled
import com.noteflowai.app.viewmodel.MainViewModel
import com.noteflowai.app.viewmodel.YouTubeViewModel
import com.noteflowai.app.viewmodel.DocumentViewModel
import com.noteflowai.app.viewmodel.BackupDriveViewModel
import com.noteflowai.app.viewmodel.SlideViewModel

enum class Screen {
    HOME, RECORD, NOTES, NOTE_DETAIL, SCAN, YOUTUBE, DOCUMENT, CHAT, SETTINGS, GRAPH, MEMORY, DIGEST, ACTION_CENTER, MEMORY_INBOX, DECISION_TIMELINE, COMMITMENT_DASHBOARD, CHANGE_ANALYSIS, CONFLICT_DETECTION, WEEKLY_REVIEW, EVALUATION, TIMELINE, PRIVACY_DASHBOARD
}

@OptIn(
    ExperimentalMaterial3Api::class,
    ExperimentalMaterial3WindowSizeClassApi::class,
    ExperimentalLayoutApi::class
)
@Composable
fun NoteFlowApp(
    viewModel: MainViewModel = viewModel(),
    widgetAction: MutableState<String?>? = null,
    deepLinkScreen: MutableState<String?>? = null,
    widgetOpenNoteFileName: MutableState<String?>? = null,
    incomingShare: MutableState<com.noteflowai.app.IncomingSharePayload?>? = null
) {
    var currentScreen by rememberSaveable { mutableStateOf(Screen.HOME) }
    var backStack by rememberSaveable { mutableStateOf(listOf<String>()) }
    fun navigateTo(target: Screen, clearStackForTab: Boolean = false) {
        if (target == currentScreen) return
        if (clearStackForTab) {
            backStack = if (target == Screen.HOME) emptyList() else listOf(Screen.HOME.name)
            currentScreen = target
        } else {
            val updated = if (backStack.lastOrNull() == currentScreen.name) {
                backStack
            } else {
                (backStack + currentScreen.name).takeLast(25)
            }
            backStack = updated
            currentScreen = target
        }
    }
    fun navigateBack() {
        if (currentScreen == Screen.NOTE_DETAIL) {
            viewModel.clearSelection()
        }
        val stack = backStack.toMutableList()
        var target: Screen? = null
        while (stack.isNotEmpty()) {
            val candidate = runCatching { Screen.valueOf(stack.removeAt(stack.lastIndex)) }.getOrNull()
            if (candidate != null && candidate != currentScreen) {
                target = candidate
                break
            }
        }
        backStack = stack
        currentScreen = target ?: Screen.HOME
    }
    val context = LocalContext.current
    val activity = context as ComponentActivity
    val windowSizeClass = calculateWindowSizeClass(activity)
    val isCompact = windowSizeClass.widthSizeClass == WindowWidthSizeClass.Compact
    var showIntro by rememberSaveable {
        mutableStateOf(!IntroPrefs.hasShown(context) && !OnboardingPrefs.hasShown(context))
    }
    // Permission request flow: intro -> permissions (single unified intro)
    var introComplete by rememberSaveable { mutableStateOf(!showIntro) }
    val notifPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { _ -> }
    val micPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { _ ->
        // After mic permission, request notification permission
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            notifPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }
    // When intro completes, start permission request chain
    LaunchedEffect(showIntro, introComplete) {
        if (!introComplete && !showIntro) {
            introComplete = true
            micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
        }
    }
    val youtubeViewModel: YouTubeViewModel = viewModel()
    val documentViewModel: DocumentViewModel = viewModel()
    val backupDriveViewModel: BackupDriveViewModel = viewModel()
    val slideViewModel: SlideViewModel = viewModel()
    // Wire delegation: MainViewModel.scheduleAutoSync → BackupDriveViewModel
    LaunchedEffect(backupDriveViewModel) { viewModel.backupDriveViewModel = backupDriveViewModel }

    // Scroll position restoration per screen
    val scrollStates = remember {
        mutableMapOf<Screen, androidx.compose.foundation.lazy.LazyListState>()
    }
    @androidx.compose.runtime.Composable
    fun scrollStateFor(screen: Screen): androidx.compose.foundation.lazy.LazyListState {
        return scrollStates.getOrPut(screen) {
            androidx.compose.foundation.lazy.rememberLazyListState()
        }
    }

    // Handle widget quick actions
    LaunchedEffect(widgetAction?.value) {
        val action = widgetAction?.value
        if (action != null) {
            when (action) {
                MainActivity.ACTION_WIDGET_RECORD -> {
                    navigateTo(Screen.RECORD)
                    if (ContextCompat.checkSelfPermission(context, android.Manifest.permission.RECORD_AUDIO)
                        == android.content.pm.PackageManager.PERMISSION_GRANTED
                    ) {
                        viewModel.startRecording()
                    }
                }
                MainActivity.ACTION_WIDGET_NOTE -> {
                    navigateTo(Screen.NOTES, clearStackForTab = true)
                    viewModel.showNewNoteDialog()
                }
                MainActivity.ACTION_WIDGET_CHAT -> {
                    navigateTo(Screen.CHAT, clearStackForTab = true)
                }
                MainActivity.ACTION_WIDGET_SEARCH -> {
                    navigateTo(Screen.NOTES, clearStackForTab = true)
                }
            }
            widgetAction.value = null
        }
    }

    // Handle widget note-click: navigate to Notes screen and select the tapped note
    LaunchedEffect(widgetOpenNoteFileName?.value) {
        val fileName = widgetOpenNoteFileName?.value
        if (fileName != null) {
            navigateTo(Screen.NOTES, clearStackForTab = true)
            viewModel.selectNoteByFileName(fileName)
            widgetOpenNoteFileName.value = null
        }
    }

    // Handle deep links
    LaunchedEffect(deepLinkScreen?.value) {
        val dl = deepLinkScreen?.value
        if (dl != null) {
            if (dl == "NEW_NOTE") {
                navigateTo(Screen.NOTES, clearStackForTab = true)
                viewModel.showNewNoteDialog()
            } else {
                runCatching { navigateTo(Screen.valueOf(dl)) }
            }
            deepLinkScreen.value = null
        }
    }

    // Handle external Share Sheet (ACTION_SEND / ACTION_SEND_MULTIPLE)
    LaunchedEffect(incomingShare?.value) {
        val payload = incomingShare?.value ?: return@LaunchedEffect
        incomingShare.value = null
        when (payload) {
            is com.noteflowai.app.IncomingSharePayload.SharedText -> {
                val title = payload.subject?.take(60)
                    ?: payload.text.lineSequence().firstOrNull { it.isNotBlank() }?.trim()?.take(48)
                    ?: "Shared Note"
                viewModel.createNewNote(title = title, content = payload.text, openAfterCreate = true)
                navigateTo(Screen.NOTE_DETAIL)
            }
            is com.noteflowai.app.IncomingSharePayload.SharedUris -> {
                val mime = payload.mimeType.lowercase()
                if (mime.startsWith("audio/")) {
                    payload.uris.forEach { viewModel.importAudioFile(it) }
                    navigateTo(Screen.RECORD)
                } else {
                    viewModel.importSharedDocuments(payload.uris, mime) { opened ->
                        if (opened) navigateTo(Screen.NOTE_DETAIL)
                    }
                }
            }
        }
    }

    val tabScreens = setOf(Screen.NOTES, Screen.CHAT, Screen.MEMORY, Screen.SETTINGS, Screen.HOME)

    // Nav-layer flag guards: hub cards hide disabled features, but deep
    // links and widgets can request any destination — bounce those to Memory.
    val decisionTimelineOn by viewModel.decisionTimelineEnabled.collectAsStateWithLifecycle()
    val commitmentDashboardOn by viewModel.commitmentDashboardEnabled.collectAsStateWithLifecycle()
    val changeAnalysisOn by viewModel.changeAnalysisEnabled.collectAsStateWithLifecycle()
    val conflictDetectionOn by viewModel.conflictDetectionEnabled.collectAsStateWithLifecycle()
    val weeklyReviewOn by viewModel.weeklyReviewEnabled.collectAsStateWithLifecycle()
    val evaluationOn by viewModel.evaluationEnabled.collectAsStateWithLifecycle()
    val digestOn by viewModel.dailyDigestEnabled.collectAsStateWithLifecycle()
    LaunchedEffect(
        currentScreen, decisionTimelineOn, commitmentDashboardOn,
        changeAnalysisOn, conflictDetectionOn, weeklyReviewOn, evaluationOn, digestOn
    ) {
        val allowed = when (currentScreen) {
            Screen.DECISION_TIMELINE -> decisionTimelineOn
            Screen.COMMITMENT_DASHBOARD -> commitmentDashboardOn
            Screen.CHANGE_ANALYSIS -> changeAnalysisOn
            Screen.CONFLICT_DETECTION -> conflictDetectionOn
            Screen.WEEKLY_REVIEW -> weeklyReviewOn
            Screen.EVALUATION -> evaluationOn
            Screen.DIGEST -> digestOn
            else -> true
        }
        if (!allowed) currentScreen = Screen.MEMORY
    }

    // Handle system back button via real navigation back stack
    BackHandler(enabled = currentScreen != Screen.HOME) {
        navigateBack()
    }

    val showNavBar = currentScreen in tabScreens
    val reducedMotion = remember { computeIsReducedMotionEnabled(context) }
    val navigationMode = rememberNavigationMode()

    // Tablet master-detail: when a note is selected on wider screens, show list + detail side by side
    val tabletSelectedNote by viewModel.selectedNote.collectAsStateWithLifecycle()
    val showTabletDetail = !isCompact && (currentScreen == Screen.NOTES || currentScreen == Screen.NOTE_DETAIL) && tabletSelectedNote != null

    var showOmniCaptureSheet by remember { mutableStateOf(false) }

    // Tablet: back in detail pane clears selection
    BackHandler(enabled = showTabletDetail && currentScreen == Screen.NOTES) {
        viewModel.clearSelection()
    }

    val navBarsPadding = WindowInsets.navigationBars.asPaddingValues()
    val navBarsBottom = navBarsPadding.calculateBottomPadding()
    val navBarsHorizontal = WindowInsets.navigationBars.only(WindowInsetsSides.Horizontal).asPaddingValues()

    val screenContent: @Composable (PaddingValues) -> Unit = { paddingValues ->
        val isImeVisible = WindowInsets.isImeVisible
        val layoutDirection = LocalLayoutDirection.current
        val scaffoldBottom = paddingValues.calculateBottomPadding()
        // When showNavBar is true, Scaffold's NavigationBar handles bottom spacing.
        // When showNavBar is false, ensure screens clear 3-button or gesture navigation.
        val effectiveBottom = when {
            isImeVisible -> 0.dp
            showNavBar -> scaffoldBottom
            else -> maxOf(scaffoldBottom, navBarsBottom)
        }
        Box(modifier = Modifier
            .fillMaxSize()
            .padding(
                top = paddingValues.calculateTopPadding(),
                bottom = effectiveBottom,
                start = navBarsHorizontal.calculateStartPadding(layoutDirection),
                end = navBarsHorizontal.calculateEndPadding(layoutDirection)
            )
        ) {
            SharedTransitionLayout {
            AnimatedContent(
                targetState = currentScreen,
                transitionSpec = {
                    val instantSpec = tween<Float>(durationMillis = 1, easing = LinearEasing)

                    // Detail screens (note, youtube, document): container transform — expand in
                    if (targetState == Screen.NOTE_DETAIL || targetState == Screen.YOUTUBE || targetState == Screen.DOCUMENT) {
                        if (reducedMotion) {
                            fadeIn(instantSpec) togetherWith fadeOut(instantSpec)
                        } else {
                            fadeIn(spring(stiffness = Spring.StiffnessLow)) + expandVertically(
                                animationSpec = spring(
                                    dampingRatio = Spring.DampingRatioLowBouncy,
                                    stiffness = Spring.StiffnessLow
                                )
                            ) togetherWith fadeOut(animationSpec = spring(stiffness = Spring.StiffnessMedium))
                        }
                    }
                    // Modal screens (chat): fade-through
                    else if (targetState == Screen.CHAT) {
                        if (reducedMotion) {
                            fadeIn(instantSpec) togetherWith fadeOut(instantSpec)
                        } else {
                            fadeIn(spring(stiffness = Spring.StiffnessLow)) togetherWith
                                fadeOut(animationSpec = spring(stiffness = Spring.StiffnessMedium))
                        }
                    }
                    // Tab switches: shared axis X
                    else {
                        if (reducedMotion) {
                            fadeIn(instantSpec) togetherWith fadeOut(instantSpec)
                        } else {
                            slideInHorizontally(
                                animationSpec = spring(
                                    dampingRatio = Spring.DampingRatioNoBouncy,
                                    stiffness = Spring.StiffnessLow
                                ),
                                initialOffsetX = { if (targetState.ordinal > initialState.ordinal) it / 4 else -it / 4 }
                            ) + fadeIn(spring(stiffness = Spring.StiffnessLow)) togetherWith
                                slideOutHorizontally(
                                    animationSpec = spring(
                                        dampingRatio = Spring.DampingRatioNoBouncy,
                                        stiffness = Spring.StiffnessLow
                                    ),
                                    targetOffsetX = { if (targetState.ordinal > initialState.ordinal) -it / 4 else it / 4 }
                                ) + fadeOut(spring(stiffness = Spring.StiffnessMedium))
                        }
                    }
                },
                label = "screenTransition",
                modifier = Modifier.fillMaxSize()
            ) { screen ->
                // Extract animatedVisibilityScope from AnimatedContent's receiver
                val animVisScope = this@AnimatedContent
                when (screen) {
                    Screen.HOME -> HomeScreen(
                        viewModel = viewModel,
                        onNavigate = { navigateTo(it) },
                        sharedTransitionScope = this@SharedTransitionLayout,
                        animatedVisibilityScope = animVisScope
                    )
                    Screen.RECORD -> RecordScreen(
                        viewModel = viewModel,
                        lazyListState = scrollStateFor(Screen.RECORD),
                        onBack = { navigateBack() }
                    )
                    Screen.NOTES -> NotesScreen(
                        viewModel = viewModel,
                        slideViewModel = slideViewModel,
                        lazyListState = scrollStateFor(Screen.NOTES),
                        onNavigate = { navigateTo(it) },
                        sharedTransitionScope = this@SharedTransitionLayout,
                        animatedVisibilityScope = animVisScope
                    )
                    Screen.NOTE_DETAIL -> NoteDetailContent(
                        viewModel = viewModel,
                        slideViewModel = slideViewModel,
                        onBack = { navigateBack() },
                        sharedTransitionScope = this@SharedTransitionLayout,
                        animatedVisibilityScope = animVisScope
                    )
                    Screen.SCAN -> ScanScreen(
                        viewModel = viewModel,
                        onBack = { navigateBack() }
                    )
                    Screen.YOUTUBE -> YouTubeScreen(viewModel = youtubeViewModel, mainViewModel = viewModel, slideViewModel = slideViewModel, onBack = { navigateBack() })
                    Screen.DOCUMENT -> DocumentScreen(viewModel = documentViewModel, onBack = { navigateBack() })
                    Screen.CHAT -> ChatScreen(
                        viewModel = viewModel,
                        onBack = { navigateBack() },
                        onOpenNote = { fileName ->
                            viewModel.selectNoteByFileName(fileName)
                            navigateTo(Screen.NOTE_DETAIL)
                        },
                        onOpenSettings = { navigateTo(Screen.SETTINGS) }
                    )
                    Screen.SETTINGS -> SettingsScreen(
                        viewModel = viewModel,
                        backupDriveViewModel = backupDriveViewModel,
                        onBack = { navigateBack() }
                    )
                    Screen.GRAPH -> KnowledgeGraphScreen(
                        viewModel = viewModel,
                        onBack = { navigateBack() },
                        onNoteClick = { fileName ->
                            viewModel.selectNoteByFileName(fileName)
                            navigateTo(Screen.NOTE_DETAIL)
                        }
                    )
                    Screen.DIGEST -> DailyDigestScreen(
                        viewModel = viewModel,
                        onBack = { navigateBack() },
                        onOpenNote = { fileName ->
                            viewModel.selectNoteByFileName(fileName)
                            navigateTo(Screen.NOTE_DETAIL)
                        }
                    )
                    Screen.MEMORY -> MemoryHubScreen(
                        viewModel = viewModel,
                        onNavigate = { navigateTo(it) },
                        onBack = { navigateBack() }
                    )
                    Screen.ACTION_CENTER -> ActionCenterScreen(
                        viewModel = viewModel,
                        onBack = { navigateBack() },
                        onOpenNote = { fileName ->
                            viewModel.selectNoteByFileName(fileName)
                            navigateTo(Screen.NOTE_DETAIL)
                        }
                    )
                    Screen.MEMORY_INBOX -> {
                        val context = LocalContext.current
                        val reviewRepository = remember(context) { com.noteflowai.app.data.memory.repository.MemoryReviewRepository(context) }
                        val decisionRepository = remember(context) { com.noteflowai.app.data.memory.repository.DecisionRepository(context) }
                        val commitmentRepository = remember(context) { com.noteflowai.app.data.memory.repository.CommitmentRepository(context) }
                        val memoryRepository = remember(context) { com.noteflowai.app.data.memory.repository.MemoryRepository(context) }
                        val entityRepository = remember(context) { com.noteflowai.app.data.memory.repository.EntityRepository(context) }
                        MemoryInboxScreen(
                            reviewRepository = reviewRepository,
                            decisionRepository = decisionRepository,
                            commitmentRepository = commitmentRepository,
                            memoryRepository = memoryRepository,
                            entityRepository = entityRepository,
                            onBack = { navigateBack() },
                            onOpenNote = { fileName ->
                                viewModel.selectNoteByFileName(fileName)
                                navigateTo(Screen.NOTE_DETAIL)
                            }
                        )
                    }
                    Screen.TIMELINE -> {
                        TimelineScreen(
                            viewModel = viewModel,
                            onBack = { navigateBack() },
                            onOpenNote = { fileName ->
                                viewModel.selectNoteByFileName(fileName)
                                navigateTo(Screen.NOTE_DETAIL)
                            }
                        )
                    }
                    Screen.DECISION_TIMELINE -> {
                        val context = LocalContext.current
                        val decisionRepository = remember(context) { com.noteflowai.app.data.memory.repository.DecisionRepository(context) }
                        DecisionTimelineScreen(
                            decisionRepository = decisionRepository,
                            onBack = { navigateBack() },
                            onOpenNote = { fileName ->
                                viewModel.selectNoteByFileName(fileName)
                                navigateTo(Screen.NOTE_DETAIL)
                            }
                        )
                    }
                    Screen.COMMITMENT_DASHBOARD -> {
                        val context = LocalContext.current
                        val commitmentRepository = remember(context) { com.noteflowai.app.data.memory.repository.CommitmentRepository(context) }
                        CommitmentDashboardScreen(
                            commitmentRepository = commitmentRepository,
                            onBack = { navigateBack() },
                            onOpenNote = { fileName ->
                                viewModel.selectNoteByFileName(fileName)
                                navigateTo(Screen.NOTE_DETAIL)
                            }
                        )
                    }
                    Screen.CHANGE_ANALYSIS -> {
                        val context = LocalContext.current
                        com.noteflowai.app.ui.screens.ChangeAnalysisScreen(
                            context = context,
                            onBack = { navigateBack() }
                        )
                    }
                    Screen.CONFLICT_DETECTION -> {
                        val context = LocalContext.current
                        val conflictRepository = remember(context) { com.noteflowai.app.data.memory.repository.ConflictRepository(context) }
                        com.noteflowai.app.ui.screens.ConflictDetectionScreen(
                            conflictRepository = conflictRepository,
                            onBack = { navigateBack() },
                            onOpenNote = { fileName ->
                                viewModel.selectNoteByFileName(fileName)
                                navigateTo(Screen.NOTE_DETAIL)
                            }
                        )
                    }
                    Screen.WEEKLY_REVIEW -> {
                        val context = LocalContext.current
                        com.noteflowai.app.ui.screens.WeeklyReviewScreen(
                            context = context,
                            onBack = { navigateBack() }
                        )
                    }
                    Screen.EVALUATION -> {
                        com.noteflowai.app.ui.screens.EvaluationScreen(
                            viewModel = viewModel,
                            onBack = { navigateBack() }
                        )
                    }
                    Screen.PRIVACY_DASHBOARD -> {
                        com.noteflowai.app.ui.screens.privacy.PrivacyDashboardScreen(
                            viewModel = viewModel,
                            backupDriveViewModel = backupDriveViewModel,
                            onBack = { navigateBack() }
                        )
                    }
                }
            }
            } // SharedTransitionLayout
        }
    }

    CompositionLocalProvider(LocalNavigationMode provides navigationMode) {
        if (isCompact) {
            Scaffold(
            contentWindowInsets = WindowInsets(0, 0, 0, 0),
            bottomBar = {
                if (showNavBar) {
                    NavigationBar {
                        // 1. HOME
                        NavigationBarItem(
                            icon = { Icon(Icons.Default.Home, contentDescription = stringResource(R.string.nav_desc_home)) },
                            label = { Text(stringResource(R.string.nav_label_home)) },
                            selected = currentScreen == Screen.HOME,
                            onClick = { navigateTo(Screen.HOME, clearStackForTab = true) }
                        )
                        // 2. LIBRARY
                        NavigationBarItem(
                            icon = { Icon(Icons.AutoMirrored.Filled.Notes, contentDescription = stringResource(R.string.nav_desc_library)) },
                            label = { Text(stringResource(R.string.nav_label_library)) },
                            selected = currentScreen == Screen.NOTES || currentScreen == Screen.NOTE_DETAIL,
                            onClick = { navigateTo(Screen.NOTES, clearStackForTab = true) }
                        )
                        // 3. OMNI-CAPTURE (Center Speed-Dial Action)
                        NavigationBarItem(
                            icon = {
                                Surface(
                                    shape = CircleShape,
                                    color = MaterialTheme.colorScheme.primary,
                                    contentColor = MaterialTheme.colorScheme.onPrimary,
                                    modifier = Modifier.size(36.dp),
                                    shadowElevation = 2.dp
                                ) {
                                    Box(contentAlignment = Alignment.Center) {
                                        Icon(
                                            Icons.Default.Add,
                                            contentDescription = stringResource(R.string.nav_desc_capture),
                                            modifier = Modifier.size(22.dp)
                                        )
                                    }
                                }
                            },
                            label = { Text(stringResource(R.string.nav_label_capture), fontWeight = FontWeight.Bold) },
                            selected = false,
                            onClick = { showOmniCaptureSheet = true }
                        )
                        // 4. RECALL
                        NavigationBarItem(
                            icon = { Icon(Icons.AutoMirrored.Filled.Chat, contentDescription = stringResource(R.string.nav_desc_recall)) },
                            label = { Text(stringResource(R.string.nav_label_recall)) },
                            selected = currentScreen == Screen.CHAT,
                            onClick = { navigateTo(Screen.CHAT, clearStackForTab = true) }
                        )
                        // 5. INSIGHTS
                        NavigationBarItem(
                            icon = { Icon(Icons.Default.Psychology, contentDescription = stringResource(R.string.nav_desc_insights)) },
                            label = { Text(stringResource(R.string.nav_label_insights)) },
                            selected = currentScreen == Screen.MEMORY,
                            onClick = { navigateTo(Screen.MEMORY, clearStackForTab = true) }
                        )
                    }
                }
            }
        ) { paddingValues -> screenContent(paddingValues) }
    } else {
        Row(modifier = Modifier.fillMaxSize()) {
            if (showNavBar) {
                NavigationRail {
                    // 1. HOME
                    NavigationRailItem(
                        icon = { Icon(Icons.Default.Home, contentDescription = stringResource(R.string.nav_desc_home)) },
                        label = { Text(stringResource(R.string.nav_label_home)) },
                        selected = currentScreen == Screen.HOME,
                        onClick = { navigateTo(Screen.HOME, clearStackForTab = true) }
                    )
                    // 2. LIBRARY
                    NavigationRailItem(
                        icon = { Icon(Icons.AutoMirrored.Filled.Notes, contentDescription = stringResource(R.string.nav_desc_library)) },
                        label = { Text(stringResource(R.string.nav_label_library)) },
                        selected = currentScreen == Screen.NOTES || currentScreen == Screen.NOTE_DETAIL,
                        onClick = { navigateTo(Screen.NOTES, clearStackForTab = true) }
                    )
                    // 3. OMNI-CAPTURE (Center Speed-Dial Action)
                    NavigationRailItem(
                        icon = {
                            Surface(
                                shape = CircleShape,
                                color = MaterialTheme.colorScheme.primary,
                                contentColor = MaterialTheme.colorScheme.onPrimary,
                                modifier = Modifier.size(36.dp),
                                shadowElevation = 2.dp
                            ) {
                                Box(contentAlignment = Alignment.Center) {
                                    Icon(
                                        Icons.Default.Add,
                                        contentDescription = stringResource(R.string.nav_desc_capture),
                                        modifier = Modifier.size(22.dp)
                                    )
                                }
                            }
                        },
                        label = { Text(stringResource(R.string.nav_label_capture), fontWeight = FontWeight.Bold) },
                        selected = false,
                        onClick = { showOmniCaptureSheet = true }
                    )
                    // 4. RECALL
                    NavigationRailItem(
                        icon = { Icon(Icons.AutoMirrored.Filled.Chat, contentDescription = stringResource(R.string.nav_desc_recall)) },
                        label = { Text(stringResource(R.string.nav_label_recall)) },
                        selected = currentScreen == Screen.CHAT,
                        onClick = { navigateTo(Screen.CHAT, clearStackForTab = true) }
                    )
                    // 5. INSIGHTS
                    NavigationRailItem(
                        icon = { Icon(Icons.Default.Psychology, contentDescription = stringResource(R.string.nav_desc_insights)) },
                        label = { Text(stringResource(R.string.nav_label_insights)) },
                        selected = currentScreen == Screen.MEMORY,
                        onClick = { navigateTo(Screen.MEMORY, clearStackForTab = true) }
                    )
                }
            }
            // Master-detail pane: Notes list (40%) + NoteDetail (60%) side by side
            if (showTabletDetail) {
                Row(modifier = Modifier.fillMaxSize()) {
                    Box(modifier = Modifier.weight(0.4f).fillMaxHeight()) {
                        SharedTransitionLayout {
                            AnimatedContent(
                                targetState = Screen.NOTES,
                                transitionSpec = {
                                    fadeIn(tween(1)) togetherWith fadeOut(tween(1))
                                },
                                label = "tabletNotesList",
                                modifier = Modifier.fillMaxSize()
                            ) {
                                NotesScreen(
                                    viewModel = viewModel,
                                    slideViewModel = slideViewModel,
                                    lazyListState = scrollStateFor(Screen.NOTES),
                                    onNavigate = { navigateTo(it) },
                                    sharedTransitionScope = this@SharedTransitionLayout,
                                    animatedVisibilityScope = this@AnimatedContent
                                )
                            }
                        }
                    }
                    VerticalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                    Box(modifier = Modifier.weight(0.6f).fillMaxHeight()) {
                        SharedTransitionLayout {
                            AnimatedContent(
                                targetState = Screen.NOTE_DETAIL,
                                transitionSpec = {
                                    fadeIn(tween(1)) togetherWith fadeOut(tween(1))
                                },
                                label = "tabletNoteDetail",
                                modifier = Modifier.fillMaxSize()
                            ) {
                                NoteDetailContent(
                                    viewModel = viewModel,
                                    slideViewModel = slideViewModel,
                                    onBack = { viewModel.clearSelection() },
                                    sharedTransitionScope = this@SharedTransitionLayout,
                                    animatedVisibilityScope = this@AnimatedContent
                                )
                            }
                        }
                    }
                }
            } else {
                screenContent(WindowInsets.navigationBars.asPaddingValues())
            }
        }
    }

    if (showIntro) {
        IntroScreen(
            onComplete = {
                IntroPrefs.markShown(context)
                OnboardingPrefs.markShown(context)
                showIntro = false
            },
            onOpenAiSettings = {
                IntroPrefs.markShown(context)
                OnboardingPrefs.markShown(context)
                showIntro = false
                navigateTo(Screen.SETTINGS)
            }
        )
    }

    if (showOmniCaptureSheet) {
        OmniCaptureSheet(
            onDismiss = { showOmniCaptureSheet = false },
            onRecordVoice = {
                navigateTo(Screen.RECORD)
                if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO)
                    == android.content.pm.PackageManager.PERMISSION_GRANTED
                ) {
                    viewModel.startRecording()
                }
            },
            onNewNote = {
                navigateTo(Screen.NOTES, clearStackForTab = true)
                viewModel.showNewNoteDialog()
            },
            onScan = {
                navigateTo(Screen.SCAN)
            },
            onImportDocument = {
                navigateTo(Screen.DOCUMENT)
            },
            onYouTube = {
                navigateTo(Screen.YOUTUBE)
            }
        )
    }
    } // CompositionLocalProvider
}
