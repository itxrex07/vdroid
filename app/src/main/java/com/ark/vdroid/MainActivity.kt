package com.ark.vdroid

import android.app.Application
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.os.Bundle
import android.util.LruCache
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.viewModelScope
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.ark.vdroid.container.ContainerSdk
import com.ark.vdroid.container.microg.MicroGManager
import com.ark.vdroid.container.microg.MicroGStatus
import com.ark.vdroid.ui.theme.VdroidTheme
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

class ShellViewModel(application: Application) : AndroidViewModel(application) {
    private val container = ContainerSdk.container(application)
    private val profile = container.profile()
    val controller = ShellController(
        container = container,
        profile = profile,
        microG = MicroGManager(application, profile),
        scope = viewModelScope
    )
}

class MainActivity : ComponentActivity() {
    private val viewModel by viewModels<ShellViewModel>()
    private var intentLaunchSeq by mutableStateOf(0)
    private var autoCloneExtra by mutableStateOf<String?>(null)
    private var autoLaunchExtra by mutableStateOf<String?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        if (savedInstanceState == null) {
            autoCloneExtra = intent?.getStringExtra("clone_pkg")
            autoLaunchExtra = intent?.getStringExtra("launch_pkg")
        }
        setContent {
            VdroidTheme {
                VdroidShellScreen(
                    viewModel = viewModel,
                    autoClone = autoCloneExtra,
                    autoLaunch = autoLaunchExtra,
                    intentSeq = intentLaunchSeq
                )
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        val clone = intent.getStringExtra("clone_pkg")
        val launch = intent.getStringExtra("launch_pkg")
        if (!clone.isNullOrBlank() || !launch.isNullOrBlank()) {
            autoCloneExtra = clone
            autoLaunchExtra = launch
            intentLaunchSeq++
        }
    }
}

private object IconBitmapCache {
    private val cache = LruCache<String, ImageBitmap>(128)

    fun get(packageName: String): ImageBitmap? = cache.get(packageName)

    fun put(packageName: String, bitmap: ImageBitmap) {
        cache.put(packageName, bitmap)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun VdroidShellScreen(
    viewModel: ShellViewModel,
    autoClone: String? = null,
    autoLaunch: String? = null,
    intentSeq: Int = 0
) {
    val controller = viewModel.controller
    val snackbarHostState = remember { SnackbarHostState() }
    val uiState by controller.state.collectAsState()

    val assistWaiter = remember {
        object {
            var current: CompletableDeferred<Unit>? = null
        }
    }
    val assistLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) {
        assistWaiter.current?.complete(Unit)
        assistWaiter.current = null
    }
    val launchAssist: suspend (Intent) -> Unit = { assistIntent ->
        assistWaiter.current?.cancel()
        val deferred = CompletableDeferred<Unit>()
        assistWaiter.current = deferred
        try {
            assistLauncher.launch(assistIntent)
            deferred.await()
        } finally {
            if (assistWaiter.current === deferred) {
                assistWaiter.current = null
            }
        }
    }

    LaunchedEffect(controller) {
        controller.messages.collect { msg ->
            snackbarHostState.showSnackbar(msg)
        }
    }

    LaunchedEffect(controller, intentSeq) {
        if (intentSeq == 0) {
            controller.initialize(autoClone, autoLaunch, launchAssist)
        } else {
            controller.handleIntentExtras(autoClone, autoLaunch, launchAssist)
        }
    }

    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner, controller) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP) {
                controller.onHostStopped()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    Scaffold(
        modifier = Modifier.fillMaxSize(),
        snackbarHost = { SnackbarHost(snackbarHostState) },
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text("VDroid")
                        Text(
                            text = if (uiState.engineReady) "Engine ready" else "Initializing...",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                },
                actions = {
                    TextButton(onClick = { controller.refreshCloned() }) {
                        Text("Refresh")
                    }
                }
            )
        },
        floatingActionButton = {
            FloatingActionButton(onClick = { controller.openPicker() }) {
                Text("+", style = MaterialTheme.typography.headlineSmall)
            }
        }
    ) { innerPadding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
        ) {
            if (uiState.loading) {
                CircularProgressIndicator(modifier = Modifier.align(Alignment.Center))
            } else {
                LazyColumn(
                    contentPadding = PaddingValues(16.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    item(key = "__microg_card__") {
                        MicroGCard(
                            status = uiState.microGStatus,
                            progress = uiState.microGProgress,
                            onInstallMicroG = { controller.installMicroG() },
                            onGoogleLogin = { controller.launchGoogleLogin(launchAssist) },
                            onOpenSettings = { controller.launchMicroGSettings(launchAssist) }
                        )
                    }
                    if (uiState.clonedApps.isEmpty()) {
                        item(key = "__empty_state__") {
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(vertical = 32.dp, horizontal = 24.dp),
                                horizontalAlignment = Alignment.CenterHorizontally
                            ) {
                                Text("No cloned apps yet", style = MaterialTheme.typography.titleMedium)
                                Spacer(Modifier.height(8.dp))
                                Text(
                                    "Tap + to clone an installed app into VDroid.",
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                    } else {
                        items(uiState.clonedApps, key = { it.packageName }) { app ->
                            ClonedAppCard(
                                app = app,
                                onLaunch = { controller.launchApp(app, launchAssist) },
                                onForceStop = { controller.forceStop(app) },
                                onClearData = { controller.clearData(app) },
                                onUninstall = { controller.uninstallApp(app) }
                            )
                        }
                    }
                }
            }
        }
    }

    if (uiState.showPicker) {
        AppPickerDialog(
            apps = uiState.installableApps,
            onDismiss = { controller.dismissPicker() },
            onSelect = { app -> controller.cloneApp(app) }
        )
    }

    AnimatedVisibility(
        visible = uiState.launchingApp != null,
        enter = fadeIn(),
        exit = fadeOut()
    ) {
        uiState.launchingApp?.let { launching ->
            GuestLaunchOverlay(
                app = launching,
                onCancel = { controller.cancelLaunch() }
            )
        }
    }
}

@Composable
private fun GuestLaunchOverlay(
    app: AppEntry,
    onCancel: () -> Unit
) {
    BackHandler(onBack = onCancel)
    Surface(
        modifier = Modifier.fillMaxSize(),
        color = MaterialTheme.colorScheme.background
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 32.dp)
        ) {
            Column(
                modifier = Modifier.align(Alignment.Center),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(16.dp)
            ) {
                AppIcon(app.packageName, app.icon, modifier = Modifier.size(72.dp))
                Text(
                    text = "Opening ${app.label}...",
                    style = MaterialTheme.typography.titleLarge,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                LinearProgressIndicator(modifier = Modifier.width(200.dp))
                Spacer(Modifier.height(8.dp))
                TextButton(onClick = onCancel) {
                    Text("Cancel")
                }
            }
        }
    }
}

@Composable
private fun ClonedAppCard(
    app: AppEntry,
    onLaunch: () -> Unit,
    onForceStop: () -> Unit,
    onClearData: () -> Unit,
    onUninstall: () -> Unit
) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                AppIcon(app.packageName, app.icon, modifier = Modifier.size(44.dp))
                Spacer(Modifier.width(12.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(app.label, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(
                        app.packageName,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                Button(onClick = onLaunch) {
                    Text("Launch")
                }
            }
            Spacer(Modifier.height(10.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = onForceStop) { Text("Stop") }
                OutlinedButton(onClick = onClearData) { Text("Clear Data") }
                Spacer(Modifier.weight(1f))
                TextButton(onClick = onUninstall) {
                    Text("Remove")
                }
            }
        }
    }
}

@Composable
private fun AppPickerDialog(
    apps: List<AppEntry>,
    onDismiss: () -> Unit,
    onSelect: (AppEntry) -> Unit
) {
    var query by remember { mutableStateOf("") }
    val filtered = remember(apps, query) {
        if (query.isBlank()) apps
        else apps.filter {
            it.label.contains(query, ignoreCase = true) ||
                it.packageName.contains(query, ignoreCase = true)
        }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Clone Installed App") },
        text = {
            Column(modifier = Modifier.height(420.dp)) {
                OutlinedTextField(
                    value = query,
                    onValueChange = { query = it },
                    placeholder = { Text("Search apps...") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                Spacer(Modifier.height(8.dp))
                LazyColumn(modifier = Modifier.weight(1f)) {
                    items(filtered, key = { it.packageName }) { app ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { onSelect(app) }
                                .padding(vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            AppIcon(app.packageName, app.icon, modifier = Modifier.size(36.dp))
                            Spacer(Modifier.width(12.dp))
                            Column {
                                Text(app.label, style = MaterialTheme.typography.bodyLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Text(
                                    app.packageName,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text("Close") }
        }
    )
}

@Composable
private fun AppIcon(packageName: String, drawable: Drawable?, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val imageBitmap by produceState<ImageBitmap?>(
        initialValue = IconBitmapCache.get(packageName),
        key1 = packageName,
        key2 = drawable
    ) {
        val cached = IconBitmapCache.get(packageName)
        if (cached != null) {
            value = cached
            return@produceState
        }
        value = null
        val resolvedDrawable = drawable ?: withContext(Dispatchers.IO) {
            runCatching { context.packageManager.getApplicationIcon(packageName) }.getOrNull()
        } ?: return@produceState
        val rasterized = withContext(Dispatchers.Default) {
            rasterizeDrawable(resolvedDrawable, maxSizePx = 128).asImageBitmap()
        }
        IconBitmapCache.put(packageName, rasterized)
        value = rasterized
    }
    if (imageBitmap != null) {
        Image(bitmap = imageBitmap!!, contentDescription = null, modifier = modifier)
    } else {
        Box(modifier = modifier)
    }
}

private fun rasterizeDrawable(drawable: Drawable, maxSizePx: Int): Bitmap {
    if (drawable is BitmapDrawable && drawable.bitmap != null) {
        val bmp = drawable.bitmap
        if (bmp.width <= maxSizePx && bmp.height <= maxSizePx) {
            return bmp
        }
        val scale = minOf(maxSizePx.toFloat() / bmp.width, maxSizePx.toFloat() / bmp.height)
        val w = (bmp.width * scale).toInt().coerceAtLeast(1)
        val h = (bmp.height * scale).toInt().coerceAtLeast(1)
        return Bitmap.createScaledBitmap(bmp, w, h, true)
    }
    val w = drawable.intrinsicWidth.coerceIn(1, maxSizePx)
    val h = drawable.intrinsicHeight.coerceIn(1, maxSizePx)
    val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
    val canvas = Canvas(bmp)
    drawable.setBounds(0, 0, canvas.width, canvas.height)
    drawable.draw(canvas)
    return bmp
}

@Composable
private fun MicroGCard(
    status: MicroGStatus?,
    progress: String?,
    onInstallMicroG: () -> Unit,
    onGoogleLogin: () -> Unit,
    onOpenSettings: () -> Unit
) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            val subtitle = when {
                progress != null -> progress
                status?.isMicroG == true -> "microG active (GMS + FakeStore installed)"
                status?.gmsInstalled == true -> "Host GMS cloned (no microG)"
                else -> "microG not installed — tap Install for Google logins"
            }
            Text("Google Services (microG)", style = MaterialTheme.typography.titleMedium)
            Text(
                subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            if (progress != null) {
                CircularProgressIndicator(modifier = Modifier.size(20.dp), strokeWidth = 2.dp)
            } else {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = onInstallMicroG) {
                        Text(if (status?.isMicroG == true) "Reinstall" else "Install microG")
                    }
                    if (status?.isMicroG == true) {
                        OutlinedButton(onClick = onGoogleLogin) { Text("Google Sign-In") }
                        OutlinedButton(onClick = onOpenSettings) { Text("Settings") }
                    }
                }
            }
        }
    }
}
