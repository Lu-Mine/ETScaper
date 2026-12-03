package cn.xlumi.etscaper.ui

import android.widget.Toast
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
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
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Login
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Cloud
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Description
import androidx.compose.material.icons.rounded.Fingerprint
import androidx.compose.material.icons.rounded.Headphones
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.MailOutline
import androidx.compose.material.icons.rounded.NetworkCheck
import androidx.compose.material.icons.rounded.PersonOutline
import androidx.compose.material.icons.rounded.PhoneAndroid
import androidx.compose.material.icons.rounded.RecordVoiceOver
import androidx.compose.material.icons.rounded.Smartphone
import androidx.compose.material.icons.rounded.Sms
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material.icons.rounded.VerifiedUser
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material.icons.rounded.VisibilityOff
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import cn.xlumi.etscaper.BuildConfig
import cn.xlumi.etscaper.core.model.AppMode
import cn.xlumi.etscaper.ui.theme.EtsMotion

/** 登录页要触发的动作，集中成一个对象，避免一层层传十几个 lambda。 */
data class LoginActions(
    val onModeChange: (AppMode) -> Unit,
    val onLocalLogin: (String, String) -> Unit,
    val onHostedLogin: (phone: String, password: String, smsCode: String, remember: Boolean) -> Unit,
    val onXlumiSignIn: (account: String, password: String) -> Unit,
    val onXlumiSendOtp: (email: String) -> Unit,
    val onXlumiSignInOtp: (email: String, code: String) -> Unit,
    val onXlumiVerifyTwoFactor: (code: String) -> Unit,
    val onXlumiOtpMode: (Boolean) -> Unit,
    val onConnectProbe: () -> Unit,
    val onTtsProbe: () -> Unit,
    val onDemo: () -> Unit,
    val onClearToolError: () -> Unit,
    val onClearLoginError: () -> Unit,
)

/**
 * 登录页（Material 3）：选模式 → 登录。
 *
 * 托管模式两段，全部在原生界面里完成：
 * 1. xLumi ID：直接调 id.xlumi.cn 的登录接口（账号密码 / 邮箱验证码 / 两步验证），
 *    授权码流程在 OkHttp 里走完，只经手一次性 ticket，不打开网页；
 * 2. e 听说账号：手机号 + 密码换 token，服务端按身份记住绑定。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun LoginScreen(
    state: UiState,
    actions: LoginActions,
    modifier: Modifier = Modifier,
) {
    // e 听说账号
    var phone by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var smsCode by remember { mutableStateOf("") }
    var passwordVisible by remember { mutableStateOf(false) }
    var rememberBinding by remember { mutableStateOf(true) }
    // xLumi ID
    var account by remember { mutableStateOf("") }
    var idPassword by remember { mutableStateOf("") }
    var idPasswordVisible by remember { mutableStateOf(false) }
    var otpEmail by remember { mutableStateOf("") }
    var otpCode by remember { mutableStateOf("") }
    var twoFactorCode by remember { mutableStateOf("") }

    var showToolsSheet by remember { mutableStateOf(false) }
    val focusManager = LocalFocusManager.current
    val context = LocalContext.current

    val hosted = state.mode == AppMode.HOSTED
    val verified = state.snapshot.oidcAuthenticated
    val provider = state.snapshot.oidcProvider.ifEmpty { "xLumi ID" }
    val identity = state.snapshot.oidcIdentity
    val isBusy = state.busy.isNotEmpty()

    val canSubmitEts = phone.isNotBlank() &&
        password.isNotBlank() &&
        !isBusy &&
        (!hosted || verified) &&
        (hosted || state.snapshot.secretConfigured)

    val submitEts: () -> Unit = {
        if (canSubmitEts) {
            focusManager.clearFocus()
            if (hosted) {
                actions.onHostedLogin(phone, password, smsCode, rememberBinding)
            } else {
                actions.onLocalLogin(phone, password)
            }
        }
    }

    // 诊断项的失败原因用系统 Toast 说明：底部面板会挡住应用内的 Snackbar。
    LaunchedEffect(state.toolError) {
        val message = state.toolError
        if (message != null) {
            Toast.makeText(context, message, Toast.LENGTH_LONG).show()
            actions.onClearToolError()
        }
    }

    Scaffold(
        modifier = modifier.fillMaxSize(),
        containerColor = MaterialTheme.colorScheme.surface,
        topBar = {
            TopAppBar(
                title = {},
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = Color.Transparent,
                ),
                actions = {
                    TextButton(
                        onClick = { showToolsSheet = true },
                        contentPadding = PaddingValues(horizontal = 12.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Tune,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp),
                        )
                        Spacer(Modifier.width(6.dp))
                        Text("诊断工具")
                    }
                },
            )
        },
    ) { innerPadding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .imePadding()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 24.dp, vertical = 16.dp),
            contentAlignment = Alignment.TopCenter,
        ) {
            Column(
                modifier = Modifier
                    .widthIn(max = 440.dp)
                    .fillMaxWidth()
                    .navigationBarsPadding(),
            ) {
                Spacer(Modifier.height(12.dp))
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(14.dp),
                ) {
                    Surface(
                        modifier = Modifier.size(48.dp),
                        shape = MaterialTheme.shapes.large,
                        color = MaterialTheme.colorScheme.primaryContainer,
                        contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Icon(
                                imageVector = Icons.Rounded.Headphones,
                                contentDescription = null,
                                modifier = Modifier.size(26.dp),
                            )
                        }
                    }
                    Text(
                        text = "ETScaper",
                        style = MaterialTheme.typography.headlineMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                }

                Spacer(Modifier.height(28.dp))

                SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                    SegmentedButton(
                        selected = !hosted,
                        onClick = { actions.onModeChange(AppMode.LOCAL) },
                        shape = SegmentedButtonDefaults.itemShape(index = 0, count = 2),
                        icon = {
                            SegmentedButtonDefaults.Icon(active = !hosted) {
                                Icon(
                                    imageVector = Icons.Rounded.Smartphone,
                                    contentDescription = null,
                                    modifier = Modifier.size(SegmentedButtonDefaults.IconSize),
                                )
                            }
                        },
                        label = { Text("本地模式") },
                    )
                    SegmentedButton(
                        selected = hosted,
                        onClick = { actions.onModeChange(AppMode.HOSTED) },
                        shape = SegmentedButtonDefaults.itemShape(index = 1, count = 2),
                        icon = {
                            SegmentedButtonDefaults.Icon(active = hosted) {
                                Icon(
                                    imageVector = Icons.Rounded.Cloud,
                                    contentDescription = null,
                                    modifier = Modifier.size(SegmentedButtonDefaults.IconSize),
                                )
                            }
                        },
                        label = { Text("托管模式") },
                    )
                }

                Spacer(Modifier.height(10.dp))

                AnimatedContent(
                    targetState = state.mode,
                    transitionSpec = {
                        EtsMotion.sharedAxisXTransform(forward = targetState == AppMode.HOSTED)
                    },
                    label = "mode-hint",
                ) { mode ->
                    Text(
                        text = if (mode == AppMode.LOCAL) {
                            "直连 e 听说，账号与记录保存在本机"
                        } else {
                            "经 $provider 验证身份，再由 ets.xlumi.cn 代为访问"
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 4.dp),
                    )
                }

                Spacer(Modifier.height(20.dp))

                Surface(
                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                    shape = MaterialTheme.shapes.extraLarge,
                    modifier = Modifier
                        .fillMaxWidth()
                        .animateContentSize(
                            animationSpec = spring(
                                dampingRatio = Spring.DampingRatioNoBouncy,
                                stiffness = Spring.StiffnessMediumLow,
                            ),
                        ),
                ) {
                    Column(
                        modifier = Modifier.padding(20.dp),
                        verticalArrangement = Arrangement.spacedBy(14.dp),
                    ) {
                        if (hosted) {
                            if (!verified) {
                                // 托管模式只用 xLumi ID 登录；e 听说账号是绑定，不是登录条件。
                                XlumiCredentials(
                                    state = state,
                                    busy = isBusy,
                                    account = account,
                                    onAccountChange = { account = it; actions.onClearLoginError() },
                                    idPassword = idPassword,
                                    onPasswordChange = { idPassword = it; actions.onClearLoginError() },
                                    idPasswordVisible = idPasswordVisible,
                                    onTogglePasswordVisible = { idPasswordVisible = !idPasswordVisible },
                                    otpEmail = otpEmail,
                                    onOtpEmailChange = { otpEmail = it; actions.onClearLoginError() },
                                    otpCode = otpCode,
                                    onOtpCodeChange = { otpCode = it; actions.onClearLoginError() },
                                    twoFactorCode = twoFactorCode,
                                    onTwoFactorChange = { twoFactorCode = it; actions.onClearLoginError() },
                                    focusManager = focusManager,
                                    actions = actions,
                                )
                            } else {
                                Column {
                                    IdentityStatus(provider = provider, identity = identity)
                                    if (!state.snapshot.loggedIn) {
                                        Spacer(Modifier.height(14.dp))
                                        HorizontalDivider(
                                            color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f),
                                        )
                                        Spacer(Modifier.height(14.dp))
                                        Text(
                                            text = "这个身份还没有绑定 e 听说账号，绑定一次之后不用再填。",
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                        Spacer(Modifier.height(12.dp))
                                        EtsAccountFields(
                                            phone = phone,
                                            onPhoneChange = {
                                                phone = it
                                                if (state.loginError != null) actions.onClearLoginError()
                                            },
                                            password = password,
                                            onPasswordChange = {
                                                password = it
                                                if (state.loginError != null) actions.onClearLoginError()
                                            },
                                            passwordVisible = passwordVisible,
                                            onTogglePasswordVisible = { passwordVisible = !passwordVisible },
                                            showSmsCode = state.needSmsCode,
                                            smsCode = smsCode,
                                            onSmsCodeChange = {
                                                smsCode = it
                                                if (state.loginError != null) actions.onClearLoginError()
                                            },
                                            enabled = !isBusy,
                                            onSubmit = submitEts,
                                            focusManager = focusManager,
                                        )
                                        Spacer(Modifier.height(12.dp))
                                        RememberBindingRow(
                                            checked = rememberBinding,
                                            enabled = !isBusy,
                                            onCheckedChange = { rememberBinding = it },
                                        )
                                        Spacer(Modifier.height(12.dp))
                                        Button(
                                            onClick = submitEts,
                                            enabled = canSubmitEts,
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .height(50.dp),
                                        ) {
                                            if (isBusy) {
                                                CircularProgressIndicator(
                                                    modifier = Modifier.size(18.dp),
                                                    strokeWidth = 2.dp,
                                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                )
                                            } else {
                                                Icon(
                                                    imageVector = Icons.AutoMirrored.Rounded.Login,
                                                    contentDescription = null,
                                                    modifier = Modifier.size(18.dp),
                                                )
                                            }
                                            Spacer(Modifier.width(8.dp))
                                            Text("绑定并继续")
                                        }
                                    }
                                }
                            }
                        } else {
                            EtsAccountFields(
                                phone = phone,
                                onPhoneChange = {
                                    phone = it
                                    if (state.loginError != null) actions.onClearLoginError()
                                },
                                password = password,
                                onPasswordChange = {
                                    password = it
                                    if (state.loginError != null) actions.onClearLoginError()
                                },
                                passwordVisible = passwordVisible,
                                onTogglePasswordVisible = { passwordVisible = !passwordVisible },
                                showSmsCode = false,
                                smsCode = smsCode,
                                onSmsCodeChange = { smsCode = it },
                                enabled = !isBusy,
                                onSubmit = submitEts,
                                focusManager = focusManager,
                            )

                            if (!state.snapshot.secretConfigured) {
                                StatusBanner(
                                    text = "缺少本地签名配置，暂无法登录本地模式",
                                    kind = BannerKind.WARN,
                                )
                            }

                            Spacer(Modifier.height(2.dp))

                            Button(
                                onClick = submitEts,
                                enabled = canSubmitEts,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(50.dp),
                            ) {
                                if (isBusy) {
                                    CircularProgressIndicator(
                                        modifier = Modifier.size(18.dp),
                                        strokeWidth = 2.dp,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                } else {
                                    Icon(
                                        imageVector = Icons.AutoMirrored.Rounded.Login,
                                        contentDescription = null,
                                        modifier = Modifier.size(18.dp),
                                    )
                                }
                                Spacer(Modifier.width(8.dp))
                                Text("登录")
                            }
                        }

                        AnimatedVisibility(
                            visible = state.loginError != null,
                            enter = expandVertically() + fadeIn(),
                            exit = shrinkVertically() + fadeOut(),
                        ) {
                            StatusBanner(
                                text = state.loginError.orEmpty(),
                                kind = BannerKind.ERROR,
                            )
                        }
                    }
                }
            }
        }
    }

    if (showToolsSheet) {
        ToolsSheet(
            state = state,
            hosted = hosted,
            onConnectProbe = actions.onConnectProbe,
            onTtsProbe = actions.onTtsProbe,
            onDemo = {
                showToolsSheet = false
                actions.onDemo()
            },
            onDismiss = { showToolsSheet = false },
        )
    }
}

/** e 听说账号输入：本地模式直接登录，托管模式只在首次绑定账号时出现。 */
@Composable
private fun EtsAccountFields(
    phone: String,
    onPhoneChange: (String) -> Unit,
    password: String,
    onPasswordChange: (String) -> Unit,
    passwordVisible: Boolean,
    onTogglePasswordVisible: () -> Unit,
    showSmsCode: Boolean,
    smsCode: String,
    onSmsCodeChange: (String) -> Unit,
    enabled: Boolean,
    onSubmit: () -> Unit,
    focusManager: androidx.compose.ui.focus.FocusManager,
) {
    Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
        OutlinedTextField(
            value = phone,
            onValueChange = onPhoneChange,
            modifier = Modifier.fillMaxWidth(),
            label = { Text("e 听说手机号") },
            placeholder = { Text("11 位手机号") },
            leadingIcon = {
                Icon(Icons.Rounded.PhoneAndroid, contentDescription = null)
            },
            singleLine = true,
            enabled = enabled,
            keyboardOptions = KeyboardOptions(
                keyboardType = KeyboardType.Phone,
                imeAction = ImeAction.Next,
            ),
            keyboardActions = KeyboardActions(
                onNext = { focusManager.moveFocus(FocusDirection.Down) },
            ),
            shape = MaterialTheme.shapes.medium,
        )

        OutlinedTextField(
            value = password,
            onValueChange = onPasswordChange,
            modifier = Modifier.fillMaxWidth(),
            label = { Text("密码") },
            leadingIcon = {
                Icon(Icons.Rounded.Lock, contentDescription = null)
            },
            trailingIcon = {
                IconButton(onClick = onTogglePasswordVisible) {
                    Icon(
                        imageVector = if (passwordVisible) {
                            Icons.Rounded.VisibilityOff
                        } else {
                            Icons.Rounded.Visibility
                        },
                        contentDescription = if (passwordVisible) "隐藏密码" else "显示密码",
                    )
                }
            },
            visualTransformation = if (passwordVisible) {
                VisualTransformation.None
            } else {
                PasswordVisualTransformation()
            },
            singleLine = true,
            enabled = enabled,
            keyboardOptions = KeyboardOptions(
                keyboardType = KeyboardType.Password,
                imeAction = if (showSmsCode) ImeAction.Next else ImeAction.Done,
            ),
            keyboardActions = KeyboardActions(onDone = { onSubmit() }),
            shape = MaterialTheme.shapes.medium,
        )

        AnimatedVisibility(
            visible = showSmsCode,
            enter = expandVertically() + fadeIn(),
            exit = shrinkVertically() + fadeOut(),
        ) {
            OutlinedTextField(
                value = smsCode,
                onValueChange = onSmsCodeChange,
                modifier = Modifier.fillMaxWidth(),
                label = { Text("短信验证码") },
                placeholder = { Text("e 听说发到手机上的验证码") },
                leadingIcon = {
                    Icon(Icons.Rounded.Sms, contentDescription = null)
                },
                singleLine = true,
                enabled = enabled,
                keyboardOptions = KeyboardOptions(
                    keyboardType = KeyboardType.Number,
                    imeAction = ImeAction.Done,
                ),
                keyboardActions = KeyboardActions(onDone = { onSubmit() }),
                shape = MaterialTheme.shapes.medium,
            )
        }
    }
}

/** xLumi ID 登录区：密码 / 邮箱验证码两种方式，外加两步验证码一步。 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun XlumiCredentials(
    state: UiState,
    busy: Boolean,
    account: String,
    onAccountChange: (String) -> Unit,
    idPassword: String,
    onPasswordChange: (String) -> Unit,
    idPasswordVisible: Boolean,
    onTogglePasswordVisible: () -> Unit,
    otpEmail: String,
    onOtpEmailChange: (String) -> Unit,
    otpCode: String,
    onOtpCodeChange: (String) -> Unit,
    twoFactorCode: String,
    onTwoFactorChange: (String) -> Unit,
    focusManager: androidx.compose.ui.focus.FocusManager,
    actions: LoginActions,
) {
    val provider = state.snapshot.oidcProvider.ifEmpty { "xLumi ID" }

    if (state.xlumiTwoFactor) {
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(
                text = "该账号启用了两步验证，输入验证器或备份码里的 6 位数字。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            OutlinedTextField(
                value = twoFactorCode,
                onValueChange = onTwoFactorChange,
                modifier = Modifier.fillMaxWidth(),
                label = { Text("两步验证码") },
                leadingIcon = { Icon(Icons.Rounded.VerifiedUser, contentDescription = null) },
                singleLine = true,
                enabled = !busy,
                keyboardOptions = KeyboardOptions(
                    keyboardType = KeyboardType.Number,
                    imeAction = ImeAction.Done,
                ),
                keyboardActions = KeyboardActions(
                    onDone = {
                        if (twoFactorCode.isNotBlank()) actions.onXlumiVerifyTwoFactor(twoFactorCode)
                    },
                ),
                shape = MaterialTheme.shapes.medium,
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(
                    onClick = { actions.onXlumiVerifyTwoFactor(twoFactorCode) },
                    enabled = !busy && twoFactorCode.isNotBlank(),
                    modifier = Modifier.weight(1f),
                ) { Text("验证并继续") }
                TextButton(
                    onClick = { actions.onXlumiOtpMode(state.xlumiOtpMode) },
                    enabled = !busy,
                ) { Text("返回") }
            }
        }
        return
    }

    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Surface(
                modifier = Modifier.size(36.dp),
                shape = MaterialTheme.shapes.medium,
                color = MaterialTheme.colorScheme.surfaceContainerHigh,
                contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(
                        imageVector = Icons.Rounded.Fingerprint,
                        contentDescription = null,
                        modifier = Modifier.size(20.dp),
                    )
                }
            }
            Spacer(Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = provider,
                    style = MaterialTheme.typography.titleSmall,
                )
                Text(
                    text = "用统一账号登录，验证一次即可记住 e 听说账号",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }

        SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
            SegmentedButton(
                selected = !state.xlumiOtpMode,
                onClick = { actions.onXlumiOtpMode(false) },
                shape = SegmentedButtonDefaults.itemShape(index = 0, count = 2),
                enabled = !busy,
                label = { Text("密码登录") },
            )
            SegmentedButton(
                selected = state.xlumiOtpMode,
                onClick = { actions.onXlumiOtpMode(true) },
                shape = SegmentedButtonDefaults.itemShape(index = 1, count = 2),
                enabled = !busy,
                label = { Text("邮箱验证码") },
            )
        }

        if (state.xlumiOtpMode) {
            OutlinedTextField(
                value = otpEmail,
                onValueChange = onOtpEmailChange,
                modifier = Modifier.fillMaxWidth(),
                label = { Text("邮箱") },
                placeholder = { Text("xLumi ID 绑定的邮箱") },
                leadingIcon = { Icon(Icons.Rounded.MailOutline, contentDescription = null) },
                singleLine = true,
                enabled = !busy,
                keyboardOptions = KeyboardOptions(
                    keyboardType = KeyboardType.Email,
                    imeAction = ImeAction.Next,
                ),
                keyboardActions = KeyboardActions(
                    onNext = { focusManager.moveFocus(FocusDirection.Down) },
                ),
                shape = MaterialTheme.shapes.medium,
            )
            OutlinedTextField(
                value = otpCode,
                onValueChange = onOtpCodeChange,
                modifier = Modifier.fillMaxWidth(),
                label = { Text("邮箱验证码") },
                leadingIcon = { Icon(Icons.Rounded.Sms, contentDescription = null) },
                trailingIcon = {
                    TextButton(
                        onClick = { actions.onXlumiSendOtp(otpEmail) },
                        enabled = !busy && otpEmail.isNotBlank(),
                    ) {
                        Text(if (state.xlumiOtpSent) "重新发送" else "发送验证码")
                    }
                },
                singleLine = true,
                enabled = !busy,
                keyboardOptions = KeyboardOptions(
                    keyboardType = KeyboardType.Number,
                    imeAction = ImeAction.Done,
                ),
                keyboardActions = KeyboardActions(
                    onDone = {
                        if (otpEmail.isNotBlank() && otpCode.isNotBlank()) {
                            actions.onXlumiSignInOtp(otpEmail, otpCode)
                        }
                    },
                ),
                shape = MaterialTheme.shapes.medium,
            )
            Button(
                onClick = { actions.onXlumiSignInOtp(otpEmail, otpCode) },
                enabled = !busy && otpEmail.isNotBlank() && otpCode.isNotBlank(),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text("验证并继续")
            }
        } else {
            OutlinedTextField(
                value = account,
                onValueChange = onAccountChange,
                modifier = Modifier.fillMaxWidth(),
                label = { Text("账号") },
                placeholder = { Text("用户名或邮箱") },
                leadingIcon = { Icon(Icons.Rounded.PersonOutline, contentDescription = null) },
                singleLine = true,
                enabled = !busy,
                keyboardOptions = KeyboardOptions(
                    keyboardType = KeyboardType.Email,
                    imeAction = ImeAction.Next,
                ),
                keyboardActions = KeyboardActions(
                    onNext = { focusManager.moveFocus(FocusDirection.Down) },
                ),
                shape = MaterialTheme.shapes.medium,
            )
            OutlinedTextField(
                value = idPassword,
                onValueChange = onPasswordChange,
                modifier = Modifier.fillMaxWidth(),
                label = { Text("密码") },
                leadingIcon = { Icon(Icons.Rounded.Lock, contentDescription = null) },
                trailingIcon = {
                    IconButton(onClick = onTogglePasswordVisible) {
                        Icon(
                            imageVector = if (idPasswordVisible) {
                                Icons.Rounded.VisibilityOff
                            } else {
                                Icons.Rounded.Visibility
                            },
                            contentDescription = if (idPasswordVisible) "隐藏密码" else "显示密码",
                        )
                    }
                },
                visualTransformation = if (idPasswordVisible) {
                    VisualTransformation.None
                } else {
                    PasswordVisualTransformation()
                },
                singleLine = true,
                enabled = !busy,
                keyboardOptions = KeyboardOptions(
                    keyboardType = KeyboardType.Password,
                    imeAction = ImeAction.Done,
                ),
                keyboardActions = KeyboardActions(
                    onDone = {
                        if (account.isNotBlank() && idPassword.isNotBlank()) {
                            actions.onXlumiSignIn(account, idPassword)
                        }
                    },
                ),
                shape = MaterialTheme.shapes.medium,
            )
            Button(
                onClick = { actions.onXlumiSignIn(account, idPassword) },
                enabled = !busy && account.isNotBlank() && idPassword.isNotBlank(),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text("登录 $provider")
            }
        }
    }
}

/** 已验证的身份：一行标题 + 一个勾，不再重复解释。 */
@Composable
private fun IdentityStatus(provider: String, identity: String) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Surface(
            modifier = Modifier.size(40.dp),
            shape = MaterialTheme.shapes.medium,
            color = MaterialTheme.colorScheme.tertiaryContainer,
            contentColor = MaterialTheme.colorScheme.onTertiaryContainer,
        ) {
            Box(contentAlignment = Alignment.Center) {
                Icon(
                    imageVector = Icons.Rounded.Fingerprint,
                    contentDescription = null,
                    modifier = Modifier.size(22.dp),
                )
            }
        }
        Spacer(Modifier.width(14.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = "$provider 已验证",
                style = MaterialTheme.typography.titleSmall,
            )
            if (identity.isNotEmpty()) {
                Spacer(Modifier.height(2.dp))
                Text(
                    text = identity,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        Icon(
            imageVector = Icons.Rounded.CheckCircle,
            contentDescription = "已验证",
            tint = MaterialTheme.colorScheme.tertiary,
            modifier = Modifier.size(22.dp),
        )
    }
}

@Composable
private fun RememberBindingRow(
    checked: Boolean,
    enabled: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(enabled = enabled) { onCheckedChange(!checked) },
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = "在此设备上记住 e 听说账号",
                style = MaterialTheme.typography.bodyMedium,
            )
            Spacer(Modifier.height(2.dp))
            Text(
                text = "账号加密保存在你的身份中心账号下，下次验证完直接进入",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Spacer(Modifier.width(12.dp))
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange,
            enabled = enabled,
        )
    }
}

/** 诊断工具面板：每项右侧直接给结论（绿勾 / 红叉），失败原因用 Toast 说明。 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ToolsSheet(
    state: UiState,
    hosted: Boolean,
    onConnectProbe: () -> Unit,
    onTtsProbe: () -> Unit,
    onDemo: () -> Unit,
    onDismiss: () -> Unit,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(bottom = 24.dp),
        ) {
            Text(
                text = "诊断工具",
                style = MaterialTheme.typography.titleLarge,
                modifier = Modifier.padding(horizontal = 24.dp, vertical = 8.dp),
            )
            Spacer(Modifier.height(4.dp))

            ToolRow(
                headline = "检测服务器连接",
                idleHint = if (hosted) {
                    "测试能否连通 ets.xlumi.cn"
                } else {
                    "测试能否连通 e 听说登录接口"
                },
                icon = Icons.Rounded.NetworkCheck,
                status = state.connect,
                onClick = onConnectProbe,
            )

            if (BuildConfig.DEBUG) {
                HorizontalDivider(modifier = Modifier.padding(horizontal = 24.dp))
                ToolRow(
                    headline = "打开示例试卷",
                    idleHint = "不登录直接预览题目与对账界面",
                    icon = Icons.Rounded.Description,
                    status = ToolStatus(),
                    onClick = onDemo,
                )
                HorizontalDivider(modifier = Modifier.padding(horizontal = 24.dp))
                ToolRow(
                    headline = "测试语音合成",
                    idleHint = "检查当前网络下语音合成是否可用",
                    icon = Icons.Rounded.RecordVoiceOver,
                    status = state.tts,
                    onClick = onTtsProbe,
                )
            }
        }
    }
}

@Composable
private fun ToolRow(
    headline: String,
    idleHint: String,
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    status: ToolStatus,
    onClick: () -> Unit,
) {
    val running = status.state == ToolState.RUNNING
    ListItem(
        headlineContent = { Text(headline) },
        supportingContent = {
            Text(
                text = when {
                    running -> "正在检测…"
                    status.detail.isNotEmpty() -> status.detail
                    else -> idleHint
                },
            )
        },
        leadingContent = {
            Icon(icon, contentDescription = null)
        },
        trailingContent = {
            when (status.state) {
                ToolState.RUNNING -> CircularProgressIndicator(
                    modifier = Modifier.size(20.dp),
                    strokeWidth = 2.dp,
                )
                ToolState.OK -> Icon(
                    imageVector = Icons.Rounded.CheckCircle,
                    contentDescription = "通过",
                    tint = MaterialTheme.colorScheme.tertiary,
                    modifier = Modifier.size(22.dp),
                )
                ToolState.FAILED -> Icon(
                    imageVector = Icons.Rounded.Close,
                    contentDescription = "未通过",
                    tint = MaterialTheme.colorScheme.error,
                    modifier = Modifier.size(22.dp),
                )
                ToolState.IDLE -> Unit
            }
        },
        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
        modifier = Modifier.clickable(enabled = !running, onClick = onClick),
    )
}