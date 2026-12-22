package com.example.ui.screens

import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.os.Build
import android.os.PersistableBundle
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Logout
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.BookmarkAdd
import androidx.compose.material.icons.filled.CloudDone
import androidx.compose.material.icons.filled.CloudSync
import androidx.compose.material.icons.filled.CloudUpload
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Language
import androidx.compose.material.icons.filled.Storage
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.credentials.CredentialManager
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ViewModelProvider.AndroidViewModelFactory.Companion.APPLICATION_KEY
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.example.R
import com.example.data.cloud.CloudSyncRepository
import com.example.data.cloud.attemptAutoSignIn
import com.example.data.cloud.authStateFlow
import com.example.data.cloud.checkPendingGoogleSignInResult
import com.example.data.cloud.findActivity
import com.example.data.cloud.onGoogleBrowserSignInClicked
import com.example.data.cloud.onGoogleSignInClicked
import com.example.data.cloud.safeFirebaseAuthOrNull
import com.example.data.cloud.signOutFromGoogle
import com.example.data.local.AntigravityDao
import com.example.data.local.ServerProfileEntity
import com.example.data.remote.RetainedWebViewManager
import com.example.notifications.PulseNotificationManager
import com.example.ui.theme.CrimsonError
import com.example.ui.theme.EmeraldOnline
import com.example.ui.theme.LocalAppearanceSettings
import com.example.ui.theme.frostedGlass
import com.example.viewmodel.AuthenticatedCloudSyncViewModel
import com.example.viewmodel.CloudUiState
import com.google.firebase.auth.FirebaseUser
import com.google.firebase.firestore.FirebaseFirestore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch

@Composable
fun StorageAndCloudSyncScreen(
    dao: AntigravityDao,
    localProfiles: List<ServerProfileEntity>,
    onConnectHostUrl: (name: String, endpointUrl: String, authToken: String) -> Unit,
    onInsertPromptIntoRemote: (String) -> Unit,
    onOpenAddHostModal: () -> Unit,
    onClearLocalData: () -> Unit = {},
    onBeforeSignOut: () -> Unit = {},
    onDeleteLocalProfile: ((String) -> Unit)? = null
) {
    val context = LocalContext.current
    val appearance = LocalAppearanceSettings.current
    val bg = appearance.backgroundColor
    val surface = appearance.surfaceColor
    val elevated = appearance.elevatedSurfaceColor
    val border = appearance.borderColor
    val fg = appearance.foregroundColor
    val secondaryFg = appearance.secondaryTextColor
    val accent = appearance.accentColor
    val onAccent = appearance.onAccentColor
    val successColor = appearance.successColor
    val errorColor = appearance.errorColor
    val isFrostedGlass = appearance.isFrostedGlassEnabled

    val fallbackScope = rememberCoroutineScope()
    val authScope = remember(context, fallbackScope) {
        (context.findActivity() as? LifecycleOwner)?.lifecycleScope ?: fallbackScope
    }
    val credentialManager = remember { CredentialManager.create(context) }
    val firebaseAuth = remember(context) { safeFirebaseAuthOrNull(context) }
    val observedUser by remember(firebaseAuth) {
        firebaseAuth?.authStateFlow() ?: flowOf(null)
    }.collectAsStateWithLifecycle(initialValue = firebaseAuth?.currentUser)
    var confirmedAuthUser by remember { mutableStateOf<FirebaseUser?>(firebaseAuth?.currentUser) }
    val currentUser = observedUser ?: confirmedAuthUser

    var authError by remember { mutableStateOf<String?>(null) }
    var authHint by remember { mutableStateOf<String?>(null) }
    var isSigningIn by remember { mutableStateOf(false) }
    var showClearConfirmDialog by remember { mutableStateOf(false) }

    LaunchedEffect(observedUser?.uid) {
        if (observedUser != null) {
            confirmedAuthUser = observedUser
            isSigningIn = false
            authError = null
            authHint = null
        } else if (firebaseAuth?.currentUser == null) {
            confirmedAuthUser = null
        }
    }

    LaunchedEffect(firebaseAuth) {
        if (currentUser == null && firebaseAuth != null) {
            checkPendingGoogleSignInResult(
                context = context,
                scope = authScope,
                onAuthUserConfirmed = { signedUser ->
                    confirmedAuthUser = signedUser
                    authError = null
                    authHint = null
                    isSigningIn = false
                },
                onAuthError = { msg ->
                    isSigningIn = false
                    authError = msg
                },
                onNoPending = {
                    attemptAutoSignIn(
                        context = context,
                        credentialManager = credentialManager,
                        onAuthSuccess = {
                            authError = null
                            authHint = null
                        },
                        onUnauthenticated = {},
                        scope = authScope,
                        onAuthUserConfirmed = { signedUser ->
                            confirmedAuthUser = signedUser
                        }
                    )
                }
            )
        }
    }

    if (showClearConfirmDialog) {
        AlertDialog(
            onDismissRequest = { showClearConfirmDialog = false },
            containerColor = surface,
            title = {
                Text(
                    text = "Clear Local Saved Hosts & History?",
                    style = MaterialTheme.typography.titleLarge,
                    color = fg
                )
            },
            text = {
                Text(
                    text = "This removes all locally saved Remote host URLs and WebView browsing cache from this phone. Your Google Cloud backups remain untouched.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = secondaryFg
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        onClearLocalData()
                        showClearConfirmDialog = false
                    },
                    colors = ButtonDefaults.buttonColors(
                        containerColor = errorColor,
                        contentColor = Color.White
                    )
                ) {
                    Text("Clear All", fontWeight = FontWeight.Bold)
                }
            },
            dismissButton = {
                TextButton(onClick = { showClearConfirmDialog = false }) {
                    Text("Cancel", color = secondaryFg)
                }
            }
        )
    }

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .background(bg)
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
        contentPadding = PaddingValues(bottom = 28.dp)
    ) {
        // 1. Saved Local Remote Hosts (Room SQLite — Always Ready)
        item {
            val hostCardShape = RoundedCornerShape(20.dp)
            Card(
                colors = CardDefaults.cardColors(containerColor = Color.Transparent),
                shape = hostCardShape,
                modifier = Modifier
                    .fillMaxWidth()
                    .frostedGlass(
                        shape = hostCardShape,
                        baseColor = surface,
                        tintColor = successColor,
                        borderColor = successColor.copy(alpha = 0.55f),
                        enabled = isFrostedGlass,
                        fillAlpha = 0.82f,
                        tintAlpha = 0.06f,
                        borderAlpha = 0.58f
                    )
                    .testTag("local_room_storage_card")
            ) {
                Column(modifier = Modifier.padding(14.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(
                                imageVector = Icons.Default.Storage,
                                contentDescription = "Saved Remote Hosts",
                                tint = successColor,
                                modifier = Modifier.size(20.dp)
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(
                                text = "Saved Remote Hosts (${localProfiles.size})",
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.Bold,
                                color = successColor
                            )
                        }

                        OutlinedButton(
                            onClick = onOpenAddHostModal,
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                            modifier = Modifier.testTag("sync_add_host_button")
                        ) {
                            Icon(
                                imageVector = Icons.Default.Add,
                                contentDescription = "Add Remote Host",
                                tint = accent,
                                modifier = Modifier.size(16.dp)
                            )
                            Spacer(modifier = Modifier.width(4.dp))
                            Text("Add Host", color = accent, fontWeight = FontWeight.Bold)
                        }
                    }

                    Spacer(modifier = Modifier.height(6.dp))

                    if (localProfiles.isEmpty()) {
                        Text(
                            text = "No Antigravity Remote hosts saved yet. Scan a QR code or paste a Remote URL to save it here and back it up to Google Cloud.",
                            style = MaterialTheme.typography.bodyMedium,
                            color = secondaryFg
                        )
                    } else {
                        localProfiles.forEach { profile ->
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(top = 8.dp)
                                    .background(elevated, RoundedCornerShape(10.dp))
                                    .border(
                                        1.dp,
                                        if (profile.isSelected) accent.copy(alpha = 0.6f) else border,
                                        RoundedCornerShape(10.dp)
                                    )
                                    .padding(10.dp),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = profile.name,
                                        style = MaterialTheme.typography.titleSmall,
                                        fontWeight = FontWeight.SemiBold,
                                        color = if (profile.isSelected) accent else fg,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                    Text(
                                        text = profile.endpointUrl,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = secondaryFg,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                                Spacer(modifier = Modifier.width(8.dp))
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Button(
                                        onClick = {
                                            onConnectHostUrl(
                                                profile.name,
                                                profile.endpointUrl,
                                                profile.authToken
                                            )
                                        },
                                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                                        colors = ButtonDefaults.buttonColors(
                                            containerColor = accent,
                                            contentColor = onAccent
                                        )
                                    ) {
                                        Icon(
                                            imageVector = Icons.Default.Language,
                                            contentDescription = "Connect",
                                            modifier = Modifier.size(14.dp)
                                        )
                                        Spacer(modifier = Modifier.width(4.dp))
                                        Text("Open", fontWeight = FontWeight.Bold)
                                    }
                                    IconButton(
                                        onClick = {
                                            val deleteHandler = onDeleteLocalProfile
                                            if (deleteHandler != null) {
                                                deleteHandler(profile.id)
                                            } else {
                                                authScope.launch(Dispatchers.IO) {
                                                    try {
                                                        dao.deleteServerProfile(profile.id)
                                                    } catch (_: Exception) {
                                                    }
                                                }
                                            }
                                        },
                                        modifier = Modifier
                                            .size(44.dp)
                                            .testTag("delete_local_host_${profile.id}")
                                    ) {
                                        Icon(
                                            imageVector = Icons.Default.DeleteOutline,
                                            contentDescription = "Delete ${profile.name}",
                                            tint = errorColor,
                                            modifier = Modifier.size(19.dp)
                                        )
                                    }
                                }
                            }
                        }

                        Spacer(modifier = Modifier.height(10.dp))
                        OutlinedButton(
                            onClick = { showClearConfirmDialog = true },
                            modifier = Modifier.testTag("clear_local_cache_button")
                        ) {
                            Text("Reset Local Saved Data", color = errorColor)
                        }
                    }
                }
            }
        }

        // 2. Google Cloud Sync Card (Cloud Backup for Remote Hosts & Reusable Prompts)
        item {
            val user = currentUser
            if (user == null) {
                val authCardShape = RoundedCornerShape(20.dp)
                Card(
                    colors = CardDefaults.cardColors(containerColor = Color.Transparent),
                    shape = authCardShape,
                    modifier = Modifier
                        .fillMaxWidth()
                        .frostedGlass(
                            shape = authCardShape,
                            baseColor = surface,
                            tintColor = accent,
                            borderColor = border,
                            enabled = isFrostedGlass,
                            fillAlpha = 0.82f,
                            tintAlpha = 0.07f,
                            borderAlpha = 0.60f
                        )
                        .testTag("cloud_auth_card")
                ) {
                    Column(modifier = Modifier.padding(14.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(
                                imageVector = Icons.Default.CloudSync,
                                contentDescription = "Cloud Sync",
                                tint = accent,
                                modifier = Modifier.size(20.dp)
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(
                                text = "Google Cloud Sync",
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.Bold,
                                color = accent
                            )
                        }
                        Spacer(modifier = Modifier.height(6.dp))
                        Text(
                            text = "Sign in with Google to back up your Antigravity Remote host URLs and save a synced library of reusable prompts you can insert into Antigravity in one tap.",
                            style = MaterialTheme.typography.bodyMedium,
                            color = secondaryFg
                        )

                        if (authError != null) {
                            Spacer(modifier = Modifier.height(8.dp))
                            Text(
                                text = authError.orEmpty(),
                                style = MaterialTheme.typography.bodyMedium,
                                color = errorColor
                            )
                        } else if (authHint != null) {
                            Spacer(modifier = Modifier.height(8.dp))
                            Text(
                                text = authHint.orEmpty(),
                                style = MaterialTheme.typography.bodySmall,
                                color = accent
                            )
                        }

                        Spacer(modifier = Modifier.height(12.dp))
                        Button(
                            onClick = {
                                isSigningIn = true
                                authError = null
                                authHint = null
                                onGoogleSignInClicked(
                                    context = context,
                                    credentialManager = credentialManager,
                                    onAuthSuccess = { isSigningIn = false },
                                    onAuthError = { msg ->
                                        isSigningIn = false
                                        authError = msg
                                    },
                                    scope = authScope,
                                    onAuthCancelled = { hintMsg ->
                                        isSigningIn = false
                                        authHint = hintMsg
                                    },
                                    onAuthUserConfirmed = { signedUser ->
                                        confirmedAuthUser = signedUser
                                        authError = null
                                        authHint = null
                                    }
                                )
                            },
                            enabled = !isSigningIn,
                            colors = ButtonDefaults.buttonColors(
                                containerColor = accent,
                                contentColor = onAccent
                            ),
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("google_sign_in_button")
                        ) {
                            if (isSigningIn) {
                                CircularProgressIndicator(
                                    modifier = Modifier.size(20.dp),
                                    color = onAccent,
                                    strokeWidth = 2.dp
                                )
                            } else {
                                Text(
                                    text = stringResource(id = R.string.sign_in_with_google),
                                    fontWeight = FontWeight.Bold
                                )
                            }
                        }

                        Spacer(modifier = Modifier.height(8.dp))
                        OutlinedButton(
                            onClick = {
                                isSigningIn = true
                                authError = null
                                authHint = null
                                onGoogleBrowserSignInClicked(
                                    context = context,
                                    onAuthSuccess = { isSigningIn = false },
                                    onAuthError = { msg ->
                                        isSigningIn = false
                                        authError = msg
                                    },
                                    scope = authScope,
                                    onAuthUserConfirmed = { signedUser ->
                                        confirmedAuthUser = signedUser
                                        authError = null
                                        authHint = null
                                    }
                                )
                            },
                            enabled = !isSigningIn,
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("google_browser_sign_in_button")
                        ) {
                            Text(
                                text = "Sign in via Browser",
                                color = accent,
                                fontWeight = FontWeight.SemiBold
                            )
                        }
                    }
                }
            } else {
                key(user.uid) {
                    val cloudViewModel: AuthenticatedCloudSyncViewModel = viewModel(
                        key = user.uid,
                        factory = viewModelFactory {
                            initializer {
                                val app = checkNotNull(this[APPLICATION_KEY])
                                val databaseId = app.getString(R.string.firestore_database_id)
                                val db = FirebaseFirestore.getInstance(databaseId)
                                AuthenticatedCloudSyncViewModel(
                                    cloudRepo = CloudSyncRepository(db),
                                    dao = dao,
                                    currentUserId = user.uid
                                )
                            }
                        }
                    )
                    AuthenticatedCloudSyncPanel(
                        userEmail = user.email ?: user.uid,
                        surface = surface,
                        elevated = elevated,
                        border = border,
                        fg = fg,
                        secondaryFg = secondaryFg,
                        accent = accent,
                        cloudViewModel = cloudViewModel,
                        onConnectHostUrl = onConnectHostUrl,
                        onInsertPromptIntoRemote = { promptText ->
                            // Only fall back to copying to clipboard if direct WebView injection fails;
                            // never overwrite the user's clipboard when injection succeeds.
                            RetainedWebViewManager.setPendingPromptInjectionResultCallback { injected ->
                                if (!injected) {
                                    copySensitiveTextToClipboard(context, "Antigravity Prompt", promptText)
                                }
                            }
                            onInsertPromptIntoRemote(promptText)
                        },
                        onSignOut = {
                            confirmedAuthUser = null
                            signOutFromGoogle(
                                context = context,
                                credentialManager = credentialManager,
                                scope = authScope,
                                onBeforeSignOut = onBeforeSignOut
                            )
                        }
                    )
                }
            }
        }
    }
}

/**
 * Copies user-authored prompt text to the Android clipboard marked as sensitive so Android 13+
 * suppresses plain-text visual clipboard previews and keyboard suggestion exposure.
 */
internal fun copySensitiveTextToClipboard(context: Context, label: String, text: String) {
    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
    val clip = ClipData.newPlainText(label, text).apply {
        val extras = PersistableBundle().apply {
            val key = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                ClipDescription.EXTRA_IS_SENSITIVE
            } else {
                "android.content.extra.IS_SENSITIVE"
            }
            putBoolean(key, true)
        }
        description.extras = extras
    }
    cm.setPrimaryClip(clip)
}

@Composable
private fun AuthenticatedCloudSyncPanel(
    userEmail: String,
    surface: Color,
    elevated: Color,
    border: Color,
    fg: Color,
    secondaryFg: Color,
    accent: Color,
    cloudViewModel: AuthenticatedCloudSyncViewModel,
    onConnectHostUrl: (name: String, endpointUrl: String, authToken: String) -> Unit,
    onInsertPromptIntoRemote: (String) -> Unit,
    onSignOut: () -> Unit
) {
    val profilesState by cloudViewModel.cloudProfilesState.collectAsStateWithLifecycle()
    val promptsState by cloudViewModel.cloudPromptsState.collectAsStateWithLifecycle()
    val syncMessage by cloudViewModel.syncMessage.collectAsStateWithLifecycle()
    val isSyncing by cloudViewModel.isSyncing.collectAsStateWithLifecycle()

    var newPromptTitle by rememberSaveable { mutableStateOf("") }
    var newPromptBody by rememberSaveable { mutableStateOf("") }
    var showAddPromptForm by rememberSaveable { mutableStateOf(false) }

    val context = LocalContext.current
    val currentAppearance = LocalAppearanceSettings.current
    val isFrostedGlass = currentAppearance.isFrostedGlassEnabled
    val onAccent = currentAppearance.onAccentColor
    val successColor = currentAppearance.successColor
    val errorColor = currentAppearance.errorColor

    LaunchedEffect(syncMessage) {
        val msg = syncMessage?.trim().orEmpty()
        if (msg.isNotEmpty() && currentAppearance.isAppEventNotificationsEnabled) {
            PulseNotificationManager.showAppActivityNotification(
                context = context,
                title = "Antigravity Cloud Sync",
                body = msg
            )
        }
    }
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        // Card A: Cloud Account & Synced Remote Hosts
        val cloudCardShape = RoundedCornerShape(20.dp)
        Card(
            colors = CardDefaults.cardColors(containerColor = Color.Transparent),
            shape = cloudCardShape,
            modifier = Modifier
                .fillMaxWidth()
                .frostedGlass(
                    shape = cloudCardShape,
                    baseColor = surface,
                    tintColor = accent,
                    borderColor = accent.copy(alpha = 0.55f),
                    enabled = isFrostedGlass,
                    fillAlpha = 0.82f,
                    tintAlpha = 0.07f,
                    borderAlpha = 0.60f
                )
                .testTag("authenticated_cloud_panel")
        ) {
            Column(modifier = Modifier.padding(14.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.weight(1f)
                    ) {
                        Icon(
                            imageVector = Icons.Default.CloudDone,
                            contentDescription = "Signed in with Google",
                            tint = accent,
                            modifier = Modifier.size(20.dp)
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Column {
                            Text(
                                text = "Google Cloud Sync Active",
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.Bold,
                                color = accent
                            )
                            Text(
                                text = userEmail,
                                style = MaterialTheme.typography.labelSmall,
                                color = secondaryFg,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }

                    OutlinedButton(
                        onClick = onSignOut,
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                        modifier = Modifier.testTag("google_sign_out_button")
                    ) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.Logout,
                            contentDescription = "Sign Out",
                            modifier = Modifier.size(15.dp)
                        )
                        Spacer(modifier = Modifier.width(4.dp))
                        Text(stringResource(id = R.string.sign_out))
                    }
                }

                Spacer(modifier = Modifier.height(12.dp))

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Button(
                        onClick = { cloudViewModel.syncAllLocalDataToCloud() },
                        enabled = !isSyncing,
                        colors = ButtonDefaults.buttonColors(
                            containerColor = accent,
                            contentColor = onAccent
                        ),
                        modifier = Modifier
                            .weight(1f)
                            .testTag("sync_local_to_cloud_button")
                    ) {
                        Icon(
                            imageVector = Icons.Default.CloudUpload,
                            contentDescription = "Backup Hosts to Cloud",
                            modifier = Modifier.size(16.dp)
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(
                            if (isSyncing) "Syncing..." else "Backup Hosts",
                            fontWeight = FontWeight.Bold
                        )
                    }

                    if (profilesState is CloudUiState.Success) {
                        val cloudProfiles = (profilesState as CloudUiState.Success).data
                        if (cloudProfiles.isNotEmpty()) {
                            OutlinedButton(
                                onClick = { cloudViewModel.restoreCloudProfilesToLocal(cloudProfiles) },
                                modifier = Modifier
                                    .weight(1f)
                                    .testTag("restore_cloud_to_local_button")
                            ) {
                                Icon(
                                    imageVector = Icons.Default.Download,
                                    contentDescription = "Restore Hosts to Phone",
                                    modifier = Modifier.size(16.dp)
                                )
                                Spacer(modifier = Modifier.width(6.dp))
                                Text("Pull Hosts (${cloudProfiles.size})")
                            }
                        }
                    }
                }

                if (syncMessage != null) {
                    Spacer(modifier = Modifier.height(8.dp))
                    Text(
                        text = syncMessage.orEmpty(),
                        style = MaterialTheme.typography.labelSmall,
                        color = successColor
                    )
                }

                Spacer(modifier = Modifier.height(12.dp))
                HorizontalDivider(color = border)
                Spacer(modifier = Modifier.height(10.dp))

                // Cloud Synced Remote Hosts
                when (val pState = profilesState) {
                    is CloudUiState.Loading -> Text(
                        "Loading cloud remote hosts...",
                        style = MaterialTheme.typography.bodyMedium,
                        color = secondaryFg
                    )
                    is CloudUiState.Error -> Text(
                        "Cloud Hosts Error: ${pState.message}",
                        style = MaterialTheme.typography.bodyMedium,
                        color = errorColor
                    )
                    is CloudUiState.Success -> {
                        Text(
                            text = "Cloud-Synced Remote Hosts (${pState.data.size})",
                            style = MaterialTheme.typography.labelLarge,
                            fontWeight = FontWeight.Bold,
                            color = fg
                        )
                        if (pState.data.isEmpty()) {
                            Text(
                                text = "Tap 'Backup Hosts' above after connecting a Remote URL to sync your hosts across devices.",
                                style = MaterialTheme.typography.bodySmall,
                                color = secondaryFg,
                                modifier = Modifier.padding(top = 4.dp)
                            )
                        } else {
                            pState.data.forEach { cp ->
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(top = 8.dp)
                                        .background(elevated, RoundedCornerShape(10.dp))
                                        .padding(10.dp),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(
                                            text = cp.name,
                                            style = MaterialTheme.typography.titleSmall,
                                            fontWeight = FontWeight.SemiBold,
                                            color = fg,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                        Text(
                                            text = cp.endpointUrl,
                                            style = MaterialTheme.typography.labelSmall,
                                            color = secondaryFg,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    }
                                    Spacer(modifier = Modifier.width(8.dp))
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        OutlinedButton(
                                            onClick = {
                                                onConnectHostUrl(cp.name, cp.endpointUrl, cp.authToken)
                                            },
                                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)
                                        ) {
                                            Text("Connect", color = accent, fontWeight = FontWeight.Bold)
                                        }
                                        IconButton(
                                            onClick = { cloudViewModel.deleteCloudServerProfile(cp.id) },
                                            modifier = Modifier
                                                .size(44.dp)
                                                .testTag("delete_cloud_host_${cp.id}")
                                        ) {
                                            Icon(
                                                imageVector = Icons.Default.DeleteOutline,
                                                contentDescription = "Delete ${cp.name} from Cloud",
                                                tint = errorColor,
                                                modifier = Modifier.size(19.dp)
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

        // Card B: Cloud-Synced Reusable Prompts Library (1-Tap Insert into Remote WebView!)
        val promptCardShape = RoundedCornerShape(20.dp)
        Card(
            colors = CardDefaults.cardColors(containerColor = Color.Transparent),
            shape = promptCardShape,
            modifier = Modifier
                .fillMaxWidth()
                .frostedGlass(
                    shape = promptCardShape,
                    baseColor = surface,
                    tintColor = accent,
                    borderColor = border,
                    enabled = isFrostedGlass,
                    fillAlpha = 0.82f,
                    tintAlpha = 0.06f,
                    borderAlpha = 0.58f
                )
                .testTag("cloud_prompt_library_card")
        ) {
            Column(modifier = Modifier.padding(14.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(
                            imageVector = Icons.Default.BookmarkAdd,
                            contentDescription = "Cloud Prompt Library",
                            tint = accent,
                            modifier = Modifier.size(20.dp)
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            text = "Synced Prompt Snippets",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold,
                            color = fg
                        )
                    }

                    OutlinedButton(
                        onClick = { showAddPromptForm = !showAddPromptForm },
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                        modifier = Modifier.testTag("toggle_add_cloud_prompt_button")
                    ) {
                        Icon(
                            imageVector = Icons.Default.Add,
                            contentDescription = "New Prompt Snippet",
                            tint = accent,
                            modifier = Modifier.size(16.dp)
                        )
                        Spacer(modifier = Modifier.width(4.dp))
                        Text(
                            text = if (showAddPromptForm) "Close" else "New Prompt",
                            color = accent,
                            fontWeight = FontWeight.Bold
                        )
                    }
                }

                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = "Save your frequently used Antigravity instructions to Google Cloud and insert them into Remote in one tap.",
                    style = MaterialTheme.typography.bodySmall,
                    color = secondaryFg
                )

                if (showAddPromptForm) {
                    Spacer(modifier = Modifier.height(10.dp))
                    OutlinedTextField(
                        value = newPromptTitle,
                        onValueChange = { newPromptTitle = it },
                        label = { Text("Snippet Title (e.g., Fix Build & Run Tests)") },
                        singleLine = true,
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("cloud_prompt_title_input")
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    OutlinedTextField(
                        value = newPromptBody,
                        onValueChange = { newPromptBody = it },
                        label = { Text("Prompt text to insert into Antigravity") },
                        minLines = 2,
                        maxLines = 4,
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("cloud_prompt_body_input")
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    Button(
                        onClick = {
                            val title = newPromptTitle.trim().ifBlank { "Saved Prompt" }
                            val body = newPromptBody.trim()
                            if (body.isNotEmpty()) {
                                cloudViewModel.bookmarkPromptToCloud(
                                    title = title,
                                    promptText = body,
                                    rolePersona = "Antigravity Remote",
                                    preferredModel = "default"
                                )
                                newPromptTitle = ""
                                newPromptBody = ""
                                showAddPromptForm = false
                            }
                        },
                        colors = ButtonDefaults.buttonColors(
                            containerColor = accent,
                            contentColor = onAccent
                        ),
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("save_cloud_prompt_button")
                    ) {
                        Text("Save Prompt to Google Cloud", fontWeight = FontWeight.Bold)
                    }
                }

                Spacer(modifier = Modifier.height(10.dp))

                when (val prState = promptsState) {
                    is CloudUiState.Loading -> Text(
                        "Loading synced prompts...",
                        style = MaterialTheme.typography.bodySmall,
                        color = secondaryFg
                    )
                    is CloudUiState.Error -> Text(
                        "Cloud Prompts Error: ${prState.message}",
                        style = MaterialTheme.typography.bodySmall,
                        color = errorColor
                    )
                    is CloudUiState.Success -> {
                        if (prState.data.isEmpty()) {
                            Text(
                                text = "No synced prompts yet. Tap '+ New Prompt' above to save your first reusable Antigravity prompt.",
                                style = MaterialTheme.typography.bodySmall,
                                color = secondaryFg
                            )
                        } else {
                            prState.data.forEach { snippet ->
                                Column(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(top = 8.dp)
                                        .background(elevated, RoundedCornerShape(10.dp))
                                        .border(1.dp, border, RoundedCornerShape(10.dp))
                                        .padding(10.dp)
                                ) {
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Text(
                                            text = snippet.title,
                                            style = MaterialTheme.typography.titleSmall,
                                            fontWeight = FontWeight.Bold,
                                            color = accent,
                                            modifier = Modifier.weight(1f)
                                        )
                                        IconButton(
                                            onClick = { cloudViewModel.deleteCloudPrompt(snippet.id) },
                                            modifier = Modifier.size(48.dp)
                                        ) {
                                            Icon(
                                                imageVector = Icons.Default.DeleteOutline,
                                                contentDescription = "Delete Prompt",
                                                tint = errorColor,
                                                modifier = Modifier.size(20.dp)
                                            )
                                        }
                                    }
                                    Text(
                                        text = snippet.promptText,
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = fg,
                                        maxLines = 4,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                    Spacer(modifier = Modifier.height(8.dp))
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.End
                                    ) {
                                        Button(
                                            onClick = { onInsertPromptIntoRemote(snippet.promptText) },
                                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                                            colors = ButtonDefaults.buttonColors(
                                                containerColor = accent,
                                                contentColor = onAccent
                                            )
                                        ) {
                                            Icon(
                                                imageVector = Icons.AutoMirrored.Filled.Send,
                                                contentDescription = "Insert into Remote",
                                                modifier = Modifier.size(14.dp)
                                            )
                                            Spacer(modifier = Modifier.width(6.dp))
                                            Text(stringResource(id = R.string.send_to_agent), fontWeight = FontWeight.Bold)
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
}
