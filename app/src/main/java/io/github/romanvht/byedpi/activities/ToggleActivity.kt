package io.github.romanvht.byedpi.activities

import android.content.Intent
import android.net.VpnService
import android.os.Bundle
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import io.github.romanvht.byedpi.data.AppStatus
import io.github.romanvht.byedpi.data.Mode
import io.github.romanvht.byedpi.services.ServiceManager
import io.github.romanvht.byedpi.services.appStatus
import io.github.romanvht.byedpi.utility.LogUtils
import io.github.romanvht.byedpi.utility.getDataStore
import java.io.File

class ToggleActivity : ComponentActivity() {
    private val vpnRegister =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
            if (it.resultCode == RESULT_OK) {
                ServiceManager.start(this, Mode.VPN)
            }
            finish()
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        handleIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleIntent(intent)
    }

    private fun handleIntent(intent: Intent?) {
        // Отдать накопленный native-лог ciadpi в logcat и в файл. Нужен для
        // разбора с телефона без root: там видно каждый connect/split/error.
        if (intent?.getBooleanExtra("dump_logs", false) == true) {
            dumpNativeLogs()
            if (intent.getBooleanExtra("finish_after", true)) {
                finish()
            }
            return
        }

        val strategy = intent?.getStringExtra("strategy")
            ?: intent?.getStringExtra("cmd_args")
        val modeStr = intent?.getStringExtra("mode")
        val dataStore = getDataStore()
        var updated = false

        if (strategy != null) {
            if (strategy != dataStore.get("byedpi_cmd_args", "")) {
                dataStore.setBlocking("byedpi_cmd_args", strategy)
                updated = true
            }
            // Строка стратегии имеет смысл только в режиме командных
            // аргументов — включаем его сами, чтобы не требовать ручной
            // настройки при управлении через adb/ярлыки.
            if (!dataStore.get("byedpi_enable_cmd_settings", false)) {
                dataStore.setBlocking("byedpi_enable_cmd_settings", true)
                updated = true
            }
        }

        if (intent?.hasExtra("enable_cmd") == true) {
            val enable = intent.getBooleanExtra("enable_cmd", true)
            if (enable != dataStore.get("byedpi_enable_cmd_settings", false)) {
                dataStore.setBlocking("byedpi_enable_cmd_settings", enable)
                updated = true
            }
        }

        if (modeStr != null) {
            val newMode = try { Mode.fromString(modeStr) } catch (_: Exception) { null }
            if (newMode != null) {
                val currentModeStr = dataStore.get("byedpi_mode", "vpn")
                if (newMode != Mode.fromString(currentModeStr)) {
                    dataStore.setBlocking("byedpi_mode", newMode.toString().lowercase())
                    updated = true
                }
            }
        }

        val onlyUpdate = intent?.getBooleanExtra("only_update", false) ?: false
        val onlyStart = intent?.getBooleanExtra("only_start", false) ?: false
        val onlyStop = intent?.getBooleanExtra("only_stop", false) ?: false

        Log.i(
            "ToggleActivity",
            "cmd=${dataStore.get("byedpi_enable_cmd_settings", false)} " +
                "mode=${dataStore.get("byedpi_mode", "vpn")} updated=$updated " +
                "start=$onlyStart stop=$onlyStop strategy=${strategy?.take(120)}"
        )

        val (status, _) = appStatus

        when {
            onlyUpdate -> { /* already updated above */ }
            onlyStart -> {
                if (status == AppStatus.Halted) {
                    start()
                } else if (updated) {
                    ServiceManager.restart(
                        this,
                        Mode.fromString(dataStore.get("byedpi_mode", "vpn"))
                    )
                }
            }
            onlyStop -> if (status == AppStatus.Running) stop()
            else -> {
                if (status == AppStatus.Halted) {
                    start()
                } else {
                    if (updated) {
                        val currentModeStr = dataStore.get("byedpi_mode", "vpn")
                        ServiceManager.restart(this, Mode.fromString(currentModeStr))
                    } else {
                        stop()
                    }
                }
            }
        }

        if (intent?.getBooleanExtra("finish_after", true) != false) {
            val currentModeStr = dataStore.get("byedpi_mode", "vpn")
            val mode = Mode.fromString(currentModeStr)
            if (status == AppStatus.Halted && !onlyStop && !onlyUpdate && mode == Mode.VPN && VpnService.prepare(this) != null) {
                return
            }
            finish()
        }
    }

    private fun dumpNativeLogs() {
        val text = try {
            LogUtils.collectLogs()
        } catch (e: Exception) {
            Log.w("ByeDpiLog", "collect failed: ${e.message}")
            null
        }
        if (text.isNullOrEmpty()) {
            Log.i("ByeDpiLog", "<empty>")
            return
        }

        val dir = getExternalFilesDir(null) ?: filesDir
        try {
            val file = File(dir, "byedpi.log")
            file.writeText(text)
            Log.i("ByeDpiLog", "file=${file.absolutePath} bytes=${text.length}")
        } catch (e: Exception) {
            Log.w("ByeDpiLog", "write failed: ${e.message}")
        }

        // logcat любит короткие записи: режем по 3500 символов и держим
        // только хвост, чтобы не выбить буфер logcat.
        val tail = if (text.length > 120_000) text.takeLast(120_000) else text
        var pos = 0
        while (pos < tail.length) {
            val end = minOf(pos + 3500, tail.length)
            Log.i("ByeDpiLog", tail.substring(pos, end))
            pos = end
        }
    }

    private fun start() {
        val currentModeStr = getDataStore().get("byedpi_mode", "vpn")
        val mode = Mode.fromString(currentModeStr)
        if (mode == Mode.VPN) {
            val intentPrepare = VpnService.prepare(this)
            if (intentPrepare != null) {
                vpnRegister.launch(intentPrepare)
            } else {
                ServiceManager.start(this, Mode.VPN)
            }
        } else {
            ServiceManager.start(this, Mode.Proxy)
        }
    }

    private fun stop() {
        ServiceManager.stop(this)
    }
}
