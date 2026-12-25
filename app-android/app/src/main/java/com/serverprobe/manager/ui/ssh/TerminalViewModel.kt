package com.serverprobe.manager.ui.ssh

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.serverprobe.manager.App
import com.serverprobe.manager.Diagnostics
import com.serverprobe.manager.data.db.AUTH_KEY
import com.serverprobe.manager.data.db.AUTH_PASSWORD
import com.serverprobe.manager.terminal.TerminalEmulator
import com.serverprobe.manager.ssh.HostKeyUnknownException
import com.serverprobe.manager.ssh.SshManager
import com.serverprobe.manager.ssh.SshSession
import com.serverprobe.manager.ssh.SshSessionKeeper
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch

class TerminalViewModel(app: Application) : AndroidViewModel(app) {

    sealed class TState {
        object Idle : TState()
        data class Connecting(val msg: String = "正在建立 SSH 连接…") : TState()
        object AwaitingHostKeyConfirm : TState()
        object Connected : TState()
        data class Closed(val reason: String?) : TState()
    }

    val state = MutableStateFlow<TState>(TState.Idle)
    val emulator = MutableStateFlow<TerminalEmulator?>(null)
    val dataVersion = MutableStateFlow(0L)
    val title = MutableStateFlow("")
    val pendingFingerprint = MutableStateFlow<String?>(null)

    private var session: SshSession? = null
    private var connectJob: Job? = null
    private var sshId: Long = 0
    private var lastCols = 0
    private var lastRows = 0
    private var started = false
    private val mgr = App.get(app)

    /**
     * 终端尺寸变化。
     * 首次（布局稳定后）以此尺寸发起连接；已连接后键盘弹出导致的行数变化
     * 只调整本地缓冲区渲染，**不改 PTY 尺寸**——避免服务器屏幕模型与
     * 显示错位（光标"消失"在键盘下方），也不触发窗口变更竞争。
     */
    fun onSize(sshId: Long, cols: Int, rows: Int) {
        if (!started) {
            started = true
            start(sshId, cols, rows)
            return
        }
        if (sshId != this.sshId) return
        // 必须**先记录**最新尺寸再看能否立刻生效：握手/认证期间 emulator 尚未
        // 创建，若此时直接 return，lastCols/lastRows 会停留在首次（可能尚未稳定
        // 的）布局上，连接完成后 PTY 就被固定成错误列数——表现为服务器按半屏宽
        // 折行、文字只占屏幕左半边。连接完成后由 View.reportSizeNow 再校准一次。
        val colsChanged = cols != lastCols
        lastCols = cols
        lastRows = rows
        if (!colsChanged) return
        val emu = emulator.value ?: return
        runCatching { emu.resize(cols, rows) }
        runCatching { session?.resize(cols, rows) }
        dataVersion.value++
    }

    fun start(sshId: Long, cols: Int, rows: Int) {
        if (this.sshId == sshId && session?.isConnected == true) return
        this.sshId = sshId
        this.lastCols = cols
        this.lastRows = rows
        connect()
    }

    private fun connect(storedFpOverride: String? = null) {
        connectJob?.cancel()
        SshSessionKeeper.detach(session)
        session?.close()
        session = null
        connectJob = viewModelScope.launch {
            state.value = TState.Connecting()
            val entity = mgr.sshRepo.byId(sshId)
            if (entity == null) {
                state.value = TState.Closed("SSH 主机不存在")
                return@launch
            }
            title.value = "${entity.username}@${entity.host}:${entity.port}"
            val params = SshManager.Params(
                host = entity.host,
                port = entity.port,
                username = entity.username,
                authType = entity.authType,
                password = if (entity.authType == AUTH_PASSWORD) mgr.sshRepo.passwordOf(entity) else null,
                privateKey = if (entity.authType == AUTH_KEY) mgr.sshRepo.privateKeyOf(entity) else null,
                keyPassphrase = mgr.sshRepo.keyPassphraseOf(entity),
                storedFingerprint = storedFpOverride ?: entity.hostKeyFingerprint,
                proxyType = entity.proxyType,
                proxyHost = entity.proxyHost,
                proxyPort = entity.proxyPort,
                proxyUser = entity.proxyUser,
                proxyPassword = mgr.sshRepo.proxyPasswordOf(entity),
            )
            try {
                // Read the dimensions after the coroutine starts.  Compose may
                // perform another layout between the first callback and this
                // point (notably while the IME is being shown), so capturing
                // them before launch can allocate a permanently narrow PTY.
                val cols = lastCols.coerceAtLeast(20)
                val rows = lastRows.coerceAtLeast(5)
                val s = SshManager.connect(params, cols, rows)
                session = s
                // 写入失败等致命错误由会话线程回调，只有这里能把原因带到界面上
                s.onError = { msg -> state.value = TState.Closed(msg) }
                // 切后台保活：App 退到后台时由前台服务顶住进程（不被冻结/回收），
                // 满 1 分钟则回调这里断开。**必须先置「已断开」再关会话**——输出泵
                // 收尾时只在状态仍为「已连接」时才用会话自身的原因覆盖，先改状态
                // 才能把"后台超时"的原因显示出来。
                SshSessionKeeper.attach(s) {
                    state.value = TState.Closed("App 切到后台超过 ${SshSessionKeeper.backgroundGraceText}")
                    runCatching { s.close() }
                }

                // 握手/认证期间 View 可能多次上报网格尺寸（键盘弹出、进入动画
                // 结束等）。onSize 已把 lastCols/lastRows 持续更新为最新值，
                // 这里以它初始化本地缓冲区，并在与 allocatePTY 时的尺寸不同时
                // 补发 window-change，保证 PTY 列数 == 屏幕可容纳列数。
                val currentCols = lastCols.coerceAtLeast(20)
                val currentRows = lastRows.coerceAtLeast(5)
                if (currentCols != cols || currentRows != rows) {
                    runCatching { s.resize(currentCols, currentRows) }
                }
                val emu = TerminalEmulator(currentCols, currentRows) { resp -> runCatching { s.write(resp) } }
                emulator.value = emu
                state.value = TState.Connected
                // 批量合并输出块：高吞吐场景（如 cat 大文件）下减少解析与重绘次数
                for (first in s.output) {
                    var batch = first
                    var size = first.size
                    while (size < 256 * 1024) {
                        val more = s.output.tryReceive().getOrNull() ?: break
                        batch += more
                        size += more.size
                    }
                    // 喂入异常不应打断会话（缩小/清屏瞬间尺寸竞争等瞬时问题）
                    runCatching { emu.feed(batch) }
                    dataVersion.value++
                }
                // 输出通道关闭 = 连接结束。带上会话记录的原因（服务器关闭 / 读取中断 /
                // 发送失败），避免界面只显示一句无从定位的"连接已断开"。
                SshSessionKeeper.detach(s)
                if (state.value is TState.Connected) {
                    state.value = TState.Closed(s.reason())
                }
            } catch (e: HostKeyUnknownException) {
                pendingFingerprint.value = e.fingerprint
                state.value = TState.AwaitingHostKeyConfirm
            } catch (e: Exception) {
                state.value = TState.Closed(e.message)
            }
        }
    }

    /** 用户确认并信任主机指纹（TOFU） */
    fun trustHostKey() {
        val fp = pendingFingerprint.value ?: return
        pendingFingerprint.value = null
        viewModelScope.launch(Dispatchers.IO) {
            val entity = mgr.sshRepo.byId(sshId) ?: return@launch
            mgr.sshRepo.save(entity.copy(hostKeyFingerprint = fp))
            connect(storedFpOverride = fp)
        }
    }

    fun rejectHostKey() {
        pendingFingerprint.value = null
        state.value = TState.Closed("已取消：主机指纹未确认")
    }

    /**
     * 发送用户输入。真正的通道写入由 [SshSession.write] 串行到它自己的专用线程上，
     * 这里只是入队。**不能**每次按键都新建一个 `Dispatchers.IO` 协程去写通道：
     * IO 是多线程池，连续两次输入会并发写同一个 sshj 通道，破坏其内部窗口/锁状态，
     * 服务器随即以 "Disconnected" 断开（点键盘即断线的根因）。
     */
    fun write(bytes: ByteArray) {
        session?.write(bytes)
    }

    /** 用户键入：复位视图滚动（由 View 自身实现，此处仅确保版本刷新） */
    fun scrollToBottomLocal() {
        dataVersion.value++
    }

    fun retry() {
        connect()
    }

    override fun onCleared() {
        val s = session
        // 后台状态下 ViewModel 被回收 = Activity 被系统销毁（开发者选项"不保留活动"、
        // 个别 ROM 的激进清理）。这不是"切后台"本身应有的行为，前台服务也救不了，
        // 落盘便于日后取证（诊断日志可复制反馈）。
        if (s != null && !SshSessionKeeper.isAppForeground()) {
            Diagnostics.log(
                getApplication<Application>(),
                "terminal session closed while app in background: ViewModel 被回收（Activity 被系统销毁？）",
            )
        }
        SshSessionKeeper.detach(s)
        s?.close()
        session = null
        super.onCleared()
    }
}
