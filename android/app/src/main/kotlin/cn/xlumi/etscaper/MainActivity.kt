package cn.xlumi.etscaper

import android.content.res.Configuration
import android.graphics.Color as AndroidColor
import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.MenuBook
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.VerticalDivider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import cn.xlumi.etscaper.core.model.AppMode
import cn.xlumi.etscaper.core.model.TaskRecord
import cn.xlumi.etscaper.ui.DetailPanePredictiveBack
import cn.xlumi.etscaper.ui.EmptyState
import cn.xlumi.etscaper.ui.HistorySheet
import cn.xlumi.etscaper.ui.HomeworkListScreen
import cn.xlumi.etscaper.ui.LoginActions
import cn.xlumi.etscaper.ui.LoginScreen
import cn.xlumi.etscaper.ui.MainViewModel
import cn.xlumi.etscaper.ui.TaskOverlay
import cn.xlumi.etscaper.ui.UiState
import cn.xlumi.etscaper.ui.WorkbenchScreen
import cn.xlumi.etscaper.ui.theme.EtsMotion
import cn.xlumi.etscaper.ui.theme.EtscaperTheme

class MainActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        val container = (application as EtsApplication).container
        setContent {
            val darkTheme = isSystemInDarkTheme()
            DisposableEffect(darkTheme) {
                enableEdgeToEdge(
                    statusBarStyle = SystemBarStyle.auto(
                        AndroidColor.TRANSPARENT,
                        AndroidColor.TRANSPARENT,
                    ) { darkTheme },
                    navigationBarStyle = SystemBarStyle.auto(
                        AndroidColor.TRANSPARENT,
                        AndroidColor.TRANSPARENT,
                    ) { darkTheme },
                )
                onDispose {}
            }
            EtscaperTheme(darkTheme = darkTheme) {
                val viewModel: MainViewModel = viewModel(factory = MainViewModel.Factory(container))
                val state by viewModel.state.collectAsStateWithLifecycle()
                AppRoot(state = state, viewModel = viewModel)
            }
        }
    }
}

@Composable
private fun AppRoot(state: UiState, viewModel: MainViewModel) {
    val navController = rememberNavController()
    val context = LocalContext.current
    val snackbarHostState = remember { SnackbarHostState() }
    var pendingExport by remember { mutableStateOf("") }
    var showHistorySheet by remember { mutableStateOf(false) }

    LaunchedEffect(state.notice, state.error) {
        val message = state.error ?: state.notice
        if (message != null) {
            snackbarHostState.showSnackbar(message)
            viewModel.clearMessages()
        }
    }

    val exportLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("text/plain"),
    ) { uri: Uri? ->
        if (uri != null && pendingExport.isNotEmpty()) {
            runCatching {
                context.contentResolver.openOutputStream(uri)?.use { stream ->
                    // UTF-8 BOM，Windows 记事本不糊码
                    stream.write(byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()))
                    stream.write(pendingExport.toByteArray(Charsets.UTF_8))
                }
            }
        }
        pendingExport = ""
    }

    fun startExport(record: TaskRecord?) {
        pendingExport = viewModel.exportText(record)
        if (pendingExport.isNotEmpty()) {
            exportLauncher.launch("etscaper-${record?.homeworkId ?: state.selected?.id ?: "export"}.txt")
        }
    }

    LaunchedEffect(state.mode) {
        if (state.mode == AppMode.HOSTED) viewModel.refreshHostedSession()
    }

    val configuration = LocalConfiguration.current
    val landscape = configuration.orientation == Configuration.ORIENTATION_LANDSCAPE

    val loginActions = remember(viewModel) {
        LoginActions(
            onModeChange = { mode ->
                viewModel.switchMode(mode)
                if (mode == AppMode.HOSTED) viewModel.refreshHostedSession()
            },
            onLocalLogin = viewModel::loginLocal,
            onHostedLogin = viewModel::loginHosted,
            onXlumiSignIn = viewModel::xlumiSignIn,
            onXlumiSendOtp = viewModel::xlumiSendOtp,
            onXlumiSignInOtp = viewModel::xlumiSignInOtp,
            onXlumiVerifyTwoFactor = viewModel::xlumiVerifyTwoFactor,
            onXlumiOtpMode = viewModel::xlumiSwitchOtpMode,
            onConnectProbe = viewModel::runConnectProbe,
            onTtsProbe = viewModel::runTtsProbe,
            onDemo = viewModel::loadDemoPaper,
            onClearToolError = viewModel::clearToolError,
            onClearLoginError = viewModel::clearLoginError,
        )
    }

    BoxWithConstraints(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.surface),
    ) {
        val wide = landscape || maxWidth >= 840.dp
        val needsLogin = !state.snapshot.loggedIn && state.paper == null

        LaunchedEffect(wide, state.snapshot.loggedIn, state.paper, state.selected) {
            if (wide) return@LaunchedEffect
            val route = navController.currentBackStackEntry?.destination?.route
            when {
                state.snapshot.loggedIn && route == "login" -> {
                    navController.navigate("list") { popUpTo("login") { inclusive = true } }
                }
                state.paper != null && route == "login" -> {
                    navController.navigate("workbench")
                }
                !state.snapshot.loggedIn && route != null && route != "login" && state.paper == null -> {
                    navController.navigate("login") { popUpTo(0) }
                }
            }
        }

        if (wide) {
            if (needsLogin) {
                LoginScreen(
                    state = state,
                    actions = loginActions,
                )
            } else {
                Row(modifier = Modifier.fillMaxSize()) {
                    Surface(
                        modifier = Modifier
                            .width(340.dp)
                            .fillMaxHeight(),
                        color = MaterialTheme.colorScheme.surfaceContainerLow,
                    ) {
                        HomeworkListScreen(
                            state = state,
                            wide = true,
                            onStatusChange = viewModel::loadHomeworks,
                            onSync = { viewModel.loadHomeworks(state.status) },
                            onSelect = viewModel::select,
                            onHistory = { showHistorySheet = true },
                            onLogout = viewModel::logout,
                        )
                    }
                    VerticalDivider(
                        color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f),
                    )
                    Surface(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxHeight(),
                        color = MaterialTheme.colorScheme.surface,
                    ) {
                        DetailPanePredictiveBack(
                            enabled = state.selected != null,
                            onBack = viewModel::clearSelection,
                        ) {
                            AnimatedContent(
                                targetState = state.selected?.id,
                                transitionSpec = {
                                    EtsMotion.fadeThroughEnter() togetherWith EtsMotion.fadeThroughExit()
                                },
                                label = "detail-pane",
                            ) { selectedId ->
                                if (selectedId != null) {
                                    WorkbenchScreen(
                                        state = state,
                                        wide = true,
                                        onBack = viewModel::clearSelection,
                                        onParse = viewModel::parseSelected,
                                        onStartAuto = viewModel::startAuto,
                                        onTab = viewModel::selectTab,
                                        onExport = { startExport(null) },
                                        onHistory = { showHistorySheet = true },
                                    )
                                } else {
                                    Box(
                                        modifier = Modifier.fillMaxSize(),
                                        contentAlignment = Alignment.Center,
                                    ) {
                                        EmptyState(
                                            icon = Icons.AutoMirrored.Rounded.MenuBook,
                                            title = "选择一份作业",
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        } else {
            NavHost(
                navController = navController,
                startDestination = "login",
                modifier = Modifier.fillMaxSize(),
                enterTransition = {
                    if (targetState.destination.route == "workbench") {
                        EtsMotion.sharedAxisXEnter(forward = true)
                    } else {
                        EtsMotion.fadeThroughEnter()
                    }
                },
                exitTransition = {
                    if (targetState.destination.route == "workbench") {
                        EtsMotion.sharedAxisXExit(forward = true)
                    } else {
                        EtsMotion.fadeThroughExit()
                    }
                },
                popEnterTransition = {
                    if (initialState.destination.route == "workbench") {
                        EtsMotion.sharedAxisXEnter(forward = false)
                    } else {
                        EtsMotion.fadeThroughEnter()
                    }
                },
                popExitTransition = {
                    if (initialState.destination.route == "workbench") {
                        EtsMotion.sharedAxisXExit(forward = false)
                    } else {
                        EtsMotion.fadeThroughExit()
                    }
                },
            ) {
                composable("login") {
                    LoginScreen(
                        state = state,
                        actions = loginActions,
                    )
                }
                composable("list") {
                    HomeworkListScreen(
                        state = state,
                        wide = false,
                        onStatusChange = viewModel::loadHomeworks,
                        onSync = { viewModel.loadHomeworks(state.status) },
                        onSelect = { homework ->
                            viewModel.select(homework)
                            navController.navigate("workbench")
                        },
                        onHistory = { showHistorySheet = true },
                        onLogout = viewModel::logout,
                    )
                }
                composable("workbench") {
                    val leaveWorkbench: () -> Unit = {
                        viewModel.clearSelection()
                        navController.popBackStack()
                    }
                    WorkbenchScreen(
                        state = state,
                        wide = false,
                        onBack = leaveWorkbench,
                        onParse = viewModel::parseSelected,
                        onStartAuto = viewModel::startAuto,
                        onTab = viewModel::selectTab,
                        onExport = { startExport(null) },
                        onHistory = { showHistorySheet = true },
                    )
                }
            }
        }

        SnackbarHost(
            hostState = snackbarHostState,
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .navigationBarsPadding()
                .imePadding()
                .padding(horizontal = 16.dp, vertical = 12.dp),
        )

        if (showHistorySheet) {
            HistorySheet(
                records = viewModel.historyRecords(),
                onPick = { record ->
                    viewModel.openHistoryTask(record)
                    showHistorySheet = false
                    if (!wide && navController.currentBackStackEntry?.destination?.route == "list") {
                        navController.navigate("workbench")
                    }
                },
                onExport = { record -> startExport(record) },
                onDismiss = { showHistorySheet = false },
            )
        }
    }

    val progress = state.progress
    if (progress != null && state.busy.isNotEmpty()) {
        TaskOverlay(
            progress = progress,
            busy = state.busy,
            stopping = state.stopping,
            onStop = viewModel::stopTask,
        )
    }
}
