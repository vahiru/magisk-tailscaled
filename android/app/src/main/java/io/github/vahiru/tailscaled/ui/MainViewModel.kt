package io.github.vahiru.tailscaled.ui

import android.app.Application
import androidx.annotation.StringRes
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import io.github.vahiru.tailscaled.BuildConfig
import io.github.vahiru.tailscaled.R
import io.github.vahiru.tailscaled.data.ControlCheck
import io.github.vahiru.tailscaled.data.ModuleInfo
import io.github.vahiru.tailscaled.data.TailscaleRepository
import io.github.vahiru.tailscaled.data.TsPrefs
import io.github.vahiru.tailscaled.data.TsStatus
import io.github.vahiru.tailscaled.data.cliErrorLine
import io.github.vahiru.tailscaled.data.isAccidentalRevertError
import io.github.vahiru.tailscaled.data.isPrivateDnsActive
import io.github.vahiru.tailscaled.root.RootProcess
import io.github.vahiru.tailscaled.root.ShellResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

enum class RootState { Checking, Granted, Denied }

data class UiState(
    val root: RootState = RootState.Checking,
    val module: ModuleInfo = ModuleInfo(),
    val status: TsStatus? = null,
    val prefs: TsPrefs? = null,
    val loaded: Boolean = false,
    val busy: Boolean = false,
    val privateDns: Boolean = false,
) {
    val bundledModuleNewer: Boolean
        get() = !module.installed || BuildConfig.MODULE_VERSION_CODE > module.versionCode
}

data class LoginState(
    val running: Boolean = false,
    val authUrl: String = "",
    val output: List<String> = emptyList(),
    val success: Boolean = false,
    val error: String = "",
    /** No login link / no progress after [LOGIN_STALL_MS]: [hints] explain what is wrong. */
    val stalled: Boolean = false,
    /** The control server self-check is running. */
    val checking: Boolean = false,
    /** Actionable findings (fake-IP DNS, stale settings, control errors, …). */
    val hints: List<String> = emptyList(),
)

private const val LOGIN_STALL_MS = 10_000L

data class TaskLog(
    val title: String,
    val lines: List<String> = emptyList(),
    val running: Boolean = true,
    val exitCode: Int? = null,
    /** Offer copy / share buttons for the output. */
    val shareable: Boolean = false,
)

sealed interface UiMessage {
    data class Res(@StringRes val id: Int, val arg: String? = null) : UiMessage
    data class Text(val text: String) : UiMessage
}

class MainViewModel(app: Application) : AndroidViewModel(app) {
    private val repo = TailscaleRepository(app)

    private val _state = MutableStateFlow(UiState())
    val state: StateFlow<UiState> = _state.asStateFlow()

    private val _login = MutableStateFlow(LoginState())
    val login: StateFlow<LoginState> = _login.asStateFlow()

    private val _task = MutableStateFlow<TaskLog?>(null)
    val task: StateFlow<TaskLog?> = _task.asStateFlow()

    private val _messages = Channel<UiMessage>(Channel.BUFFERED)
    val messages = _messages.receiveAsFlow()

    private val refreshLock = Mutex()
    private var pollJob: Job? = null
    private var loginProcess: RootProcess? = null
    @Volatile
    private var loginCancelled = false

    private fun str(@StringRes id: Int, vararg args: Any): String = getApplication<Application>().getString(id, *args)

    /** Poll only while the UI is visible. */
    fun setForeground(foreground: Boolean) {
        pollJob?.cancel()
        if (!foreground) return
        pollJob = viewModelScope.launch {
            while (isActive) {
                refresh()
                delay(if (_state.value.root == RootState.Denied) 10_000 else 3_000)
            }
        }
    }

    fun refreshNow() {
        viewModelScope.launch { refresh() }
    }

    suspend fun refresh() = refreshLock.withLock {
        if (_state.value.root != RootState.Granted) {
            val root = repo.isRoot()
            _state.update { it.copy(root = if (root) RootState.Granted else RootState.Denied, loaded = !root) }
            if (!root) return@withLock
        }
        val module = repo.probe()
        val status = if (module.daemonRunning) repo.status() else null
        val prefs = if (status != null) repo.prefs() else null
        val privateDns = isPrivateDnsActive(getApplication())
        _state.update { it.copy(module = module, status = status, prefs = prefs, privateDns = privateDns, loaded = true) }
    }

    /**
     * Runs a command with the busy indicator. A one-line failure goes to the snackbar; longer
     * CLI output (e.g. `tailscale up` explaining a flag conflict) opens in the output dialog
     * so nothing is cut off.
     */
    private fun action(title: String = "tailscale", block: suspend () -> ShellResult?) {
        viewModelScope.launch {
            _state.update { it.copy(busy = true) }
            try {
                val r = block()
                if (r != null && !r.ok) {
                    val lines = r.out.lines().filter { it.isNotBlank() }
                    if (lines.size > 1) {
                        _task.value = TaskLog(title, r.out.lines(), running = false, exitCode = r.code, shareable = true)
                    } else {
                        _messages.send(UiMessage.Text(cliErrorLine(r.out).ifBlank { "error ${r.code}" }))
                    }
                }
            } finally {
                refresh()
                _state.update { it.copy(busy = false) }
            }
        }
    }

    fun retryRoot() {
        _state.update { it.copy(root = RootState.Checking) }
        refreshNow()
    }

    /** Main switch: brings the daemon up if needed, then connects / disconnects. */
    fun setConnected(on: Boolean) = action(if (on) "tailscale up" else "tailscale down") {
        if (!on) return@action repo.down()
        if (!_state.value.module.daemonRunning) {
            val r = repo.startDaemon()
            if (!r.ok) return@action r
            refresh()
        }
        val status = _state.value.status ?: repo.status()
        if (status?.needsLogin == true || _state.value.prefs?.loggedOut == true) {
            // A bare `up` would only wait for a login link; send the user to the login screen.
            _messages.send(UiMessage.Res(R.string.msg_login_first))
            return@action null
        }
        val r = repo.up()
        when {
            r.ok -> r
            // timeout(1) kills the CLI with 124: the control server never answered.
            r.code == 124 || r.code == -2 -> {
                val c = repo.controlCheck(_state.value.prefs?.controlUrl.orEmpty())
                ShellResult(r.code, (listOf(str(R.string.up_timed_out)) + diagnose(c) + listOf("", r.out)).joinToString("\n"))
            }
            else -> r
        }
    }

    fun setDaemon(on: Boolean) = action { if (on) repo.startDaemon() else repo.stopDaemon() }
    fun restartDaemon() = action { repo.restartDaemon() }
    fun setAutostart(on: Boolean) = action { repo.setAutostart(on) }
    fun setVpnCoexist(on: Boolean) = action { repo.setVpnCoexist(on) }

    fun setPref(flag: String, on: Boolean) = action("tailscale set --$flag") { repo.set(flag, on.toString()) }
    fun setHostname(name: String) = action { repo.set("hostname", name) }
    fun useExitNode(ip: String?) = action {
        repo.useExitNode(ip).also {
            if (it.ok) _messages.send(if (ip == null) UiMessage.Res(R.string.msg_exit_node_cleared) else UiMessage.Res(R.string.msg_exit_node_set, ip))
        }
    }

    fun logout() = action { repo.logout() }

    fun ping(ip: String) {
        viewModelScope.launch {
            _task.value = TaskLog(title = "ping $ip")
            val r = repo.ping(ip)
            _task.value = TaskLog("ping $ip", r.out.lines(), running = false, exitCode = r.code)
        }
    }

    fun showLog(daemon: Boolean) {
        viewModelScope.launch {
            val title = if (daemon) "tailscaled.log" else "service.log"
            _task.value = TaskLog(title)
            _task.value = TaskLog(title, repo.readLog(daemon).lines(), running = false)
        }
    }

    fun runDiagnostics() {
        viewModelScope.launch {
            val title = "diag.txt"
            _task.value = TaskLog(title, listOf("Collecting… (up to a minute)"))
            val r = repo.diag()
            _task.value = TaskLog(title, r.out.lines(), running = false, exitCode = r.code, shareable = true)
        }
    }

    fun dismissTask() {
        _task.value = null
    }

    fun installModule() {
        viewModelScope.launch {
            val title = "module ${BuildConfig.MODULE_VERSION}"
            _task.value = TaskLog(title, listOf("- Preparing module zip"))
            val zip = repo.stageBundledModule()
            if (zip == null) {
                _task.value = TaskLog(title, listOf("! Unable to copy the bundled module"), running = false, exitCode = 1)
                return@launch
            }
            val proc = withContext(Dispatchers.IO) { repo.installModuleProcess(zip) }
            val lines = ArrayList<String>()
            val code = withContext(Dispatchers.IO) {
                proc.run { line ->
                    lines += line
                    _task.value = TaskLog(title, lines.toList())
                }
            }
            _task.value = TaskLog(title, lines.toList(), running = false, exitCode = code)
            refresh()
        }
    }

    fun reboot() = action { repo.reboot() }

    fun startLogin(controlUrl: String, hostname: String, authKey: String?) {
        if (_login.value.running) return
        loginCancelled = false
        _login.value = LoginState(running = true)
        viewModelScope.launch {
            if (!_state.value.module.daemonRunning) {
                val r = repo.startDaemon()
                if (!r.ok) {
                    _login.value = LoginState(error = cliErrorLine(r.out), output = r.out.lines())
                    return@launch
                }
            }
            val keyFile = authKey?.takeIf { it.isNotBlank() }?.let { repo.writeAuthKey(it) }
            if (authKey != null && authKey.isNotBlank() && keyFile == null) {
                _login.value = LoginState(error = "unable to write auth key")
                return@launch
            }

            // Stale exit-node prefs make `tailscale login` refuse to run whatever flags are
            // passed (allow-LAN needs --exit-node, which no longer exists): clear them first.
            var prefs = repo.prefs() ?: _state.value.prefs
            if (prefs != null && repo.clearExitNodePrefs(prefs)?.ok == true) {
                if (prefs.staleExitNodeAllowLan) addLoginHint(str(R.string.hint_stale_exit_lan))
                prefs = prefs.copy(exitNodeAllowLan = false, exitNodeId = "", exitNodeIp = "")
            }

            val watchdog = launch { loginWatchdog(controlUrl) }
            val output = ArrayList<String>()
            var code = runLogin(controlUrl, hostname, keyFile, prefs, reset = false, output)
            // Some other non-default setting (tags, operator, …) blocks the login: retry once
            // with --reset, still passing the settings this app manages.
            if (code != 0 && !loginCancelled && isAccidentalRevertError(output.joinToString("\n"))) {
                addLoginHint(str(R.string.hint_login_reset))
                output += ""
                output += "--- retrying with --reset ---"
                code = runLogin(controlUrl, hostname, keyFile, prefs, reset = true, output)
            }
            watchdog.cancel()
            loginProcess = null
            keyFile?.let { repo.removeAuthKey(it) }
            refresh()
            _login.update {
                it.copy(
                    running = false,
                    checking = false,
                    success = code == 0,
                    error = when {
                        code == 0 -> ""
                        loginCancelled -> ""
                        else -> cliErrorLine(output.joinToString("\n")).ifBlank { "exit $code" }
                    },
                )
            }
            if (code == 0) _messages.send(UiMessage.Res(R.string.msg_logged_in))
        }
    }

    /** Streams one `tailscale login` run into [output] / the login state; returns its exit code. */
    private suspend fun runLogin(
        controlUrl: String,
        hostname: String,
        keyFile: String?,
        prefs: TsPrefs?,
        reset: Boolean,
        output: MutableList<String>,
    ): Int {
        val proc = withContext(Dispatchers.IO) { repo.loginProcess(controlUrl, hostname, keyFile, prefs, reset) }
        loginProcess = proc
        if (loginCancelled) {
            proc.cancel()
            return -1
        }
        val urlRegex = Regex("""https?://\S+""")
        return withContext(Dispatchers.IO) {
            proc.run { line ->
                output += line
                val url = urlRegex.find(line)?.value
                _login.update { s -> s.copy(output = output.toList(), authUrl = url ?: s.authUrl) }
            }
        }
    }

    private fun addLoginHint(hint: String) = _login.update { if (hint in it.hints) it else it.copy(hints = it.hints + hint) }

    /**
     * If the login shows no progress after [LOGIN_STALL_MS], runs the control-server
     * self-check once and keeps looking for the auth URL in `tailscale status` (the daemon
     * knows it even when the CLI does not print it).
     */
    private suspend fun loginWatchdog(controlUrl: String) {
        delay(LOGIN_STALL_MS)
        var checked = false
        while (_login.value.running) {
            val status = repo.status()
            if (_login.value.authUrl.isBlank() && !status?.authUrl.isNullOrBlank()) {
                _login.update { it.copy(authUrl = status!!.authUrl) }
            }
            if (!checked && _login.value.authUrl.isBlank()) {
                checked = true
                _login.update { it.copy(stalled = true, checking = true) }
                val hints = diagnose(repo.controlCheck(controlUrl)).toMutableList()
                status?.backendState?.takeIf { it.isNotBlank() }?.let { hints += str(R.string.hint_backend_state, it) }
                _login.update { s -> s.copy(checking = false, hints = (s.hints + hints).distinct()) }
            }
            delay(3_000)
        }
    }

    /** Turns a control-server check into user-facing, actionable hints. */
    private fun diagnose(c: ControlCheck?): List<String> {
        if (c == null) return listOf(str(R.string.hint_check_failed))
        val hints = ArrayList<String>()
        when {
            c.address.isBlank() -> hints += str(R.string.hint_dns_failed, c.host)
            c.fakeIp -> {
                hints += when {
                    c.fakeIpRule.isNotBlank() -> str(R.string.hint_fakeip_routed, c.host, c.address, c.fakeIpRule)
                    !c.coexist -> str(R.string.hint_fakeip_coexist_off, c.host, c.address)
                    !c.fakeIpViaVpn -> str(R.string.hint_fakeip_via_vpn_off, c.host, c.address)
                    else -> str(R.string.hint_fakeip_no_route, c.host, c.address)
                }
                hints += str(R.string.hint_fakeip_filter)
            }
            else -> hints += str(R.string.hint_dns_ok, c.host, c.address)
        }
        if (!c.daemonRunning) hints += str(R.string.hint_daemon_down)
        if (c.logError.isNotBlank()) hints += str(R.string.hint_log_error, c.logError)
        return hints
    }

    fun cancelLogin() {
        loginCancelled = true
        val p = loginProcess ?: return
        viewModelScope.launch { p.cancel() }
    }

    fun resetLogin() {
        if (!_login.value.running) _login.value = LoginState()
    }
}
