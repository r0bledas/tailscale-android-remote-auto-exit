package com.example.tailscaleautoexit

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.ContextCompat

object TermuxController {
    private const val TERMUX_PACKAGE = "com.termux"
    private const val TERMUX_RUN_COMMAND_SERVICE = "com.termux.app.RunCommandService"
    private const val ACTION_RUN_COMMAND = "com.termux.RUN_COMMAND"
    private const val PERMISSION_RUN_COMMAND = "com.termux.permission.RUN_COMMAND"

    private const val EXTRA_PATH = "com.termux.RUN_COMMAND_PATH"
    private const val EXTRA_ARGUMENTS = "com.termux.RUN_COMMAND_ARGUMENTS"
    private const val EXTRA_WORKDIR = "com.termux.RUN_COMMAND_WORKDIR"
    private const val EXTRA_BACKGROUND = "com.termux.RUN_COMMAND_BACKGROUND"

    private const val TERMUX_BIN = "/data/data/com.termux/files/usr/bin"
    private const val TERMUX_HOME = "/data/data/com.termux/files/home"

    data class TermuxResult(
        val ok: Boolean,
        val statusCode: Int,
        val message: String
    )

    fun isTermuxInstalled(context: Context): Boolean {
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                context.packageManager.getPackageInfo(
                    TERMUX_PACKAGE,
                    PackageManager.PackageInfoFlags.of(0)
                )
            } else {
                @Suppress("DEPRECATION")
                context.packageManager.getPackageInfo(TERMUX_PACKAGE, 0)
            }
            true
        } catch (_: PackageManager.NameNotFoundException) {
            false
        }
    }

    fun hasRunCommandPermission(context: Context): Boolean {
        return ContextCompat.checkSelfPermission(
            context,
            PERMISSION_RUN_COMMAND
        ) == PackageManager.PERMISSION_GRANTED
    }

    fun startSshd(context: Context): TermuxResult {
        return runCommand(
            context = context,
            executablePath = "$TERMUX_BIN/sshd",
            arguments = null,
            successMessage = "Sent start sshd command to Termux. Ensure openssh is installed (pkg install openssh) and allow-external-apps=true is set in ~/.termux/termux.properties."
        )
    }

    fun stopSshd(context: Context): TermuxResult {
        return runCommand(
            context = context,
            executablePath = "$TERMUX_BIN/pkill",
            arguments = arrayOf("-x", "sshd"),
            successMessage = "Sent stop sshd command to Termux."
        )
    }

    private fun runCommand(
        context: Context,
        executablePath: String,
        arguments: Array<String>?,
        successMessage: String
    ): TermuxResult {
        if (!isTermuxInstalled(context)) {
            return TermuxResult(
                ok = false,
                statusCode = 404,
                message = "Termux ($TERMUX_PACKAGE) is not installed. Install Termux from F-Droid or GitHub Releases."
            )
        }
        if (!hasRunCommandPermission(context)) {
            return TermuxResult(
                ok = false,
                statusCode = 403,
                message = "Missing Termux permission. Grant 'Run commands in Termux environment' in Settings -> Apps -> Tailscale Auto Exit -> Permissions -> Additional permissions."
            )
        }

        val intent = Intent(ACTION_RUN_COMMAND).apply {
            component = ComponentName(TERMUX_PACKAGE, TERMUX_RUN_COMMAND_SERVICE)
            putExtra(EXTRA_PATH, executablePath)
            if (arguments != null) {
                putExtra(EXTRA_ARGUMENTS, arguments)
            }
            putExtra(EXTRA_WORKDIR, TERMUX_HOME)
            putExtra(EXTRA_BACKGROUND, true)
        }

        return try {
            val started = context.startService(intent)
            if (started == null) {
                TermuxResult(
                    ok = false,
                    statusCode = 404,
                    message = "Termux RunCommandService not found. Ensure Termux from F-Droid/GitHub is installed and initialized."
                )
            } else {
                TermuxResult(ok = true, statusCode = 200, message = successMessage)
            }
        } catch (e: SecurityException) {
            TermuxResult(
                ok = false,
                statusCode = 403,
                message = "Termux rejected the command: ${e.message ?: "permission denied"}. Check Additional permissions and set allow-external-apps=true in ~/.termux/termux.properties."
            )
        } catch (e: IllegalStateException) {
            TermuxResult(
                ok = false,
                statusCode = 409,
                message = "Android blocked starting Termux in the background (${e.message ?: "background restriction"}). Set Termux battery usage to Unrestricted or open Termux once."
            )
        } catch (e: Exception) {
            TermuxResult(
                ok = false,
                statusCode = 500,
                message = "Failed to invoke Termux: ${e.message ?: e.javaClass.simpleName}"
            )
        }
    }
}
