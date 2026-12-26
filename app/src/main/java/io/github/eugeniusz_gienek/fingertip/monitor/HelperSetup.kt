package io.github.eugeniusz_gienek.fingertip.monitor

import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import io.github.eugeniusz_gienek.fingertip.R
import io.github.eugeniusz_gienek.fingertip.Store

/**
 * What a page shows as long as there's no [Helper]: what it's for, and the two ways to start it, each of
 * them step by step until it runs.
 */
internal class HelperSetup(
    private val activity: Activity,
    private val store: Store,
    private val kit: Kit,
    private val dialogTheme: Int,
    /** What this page needs it for, in a few words and in some more. */
    title: Int,
    private val why: Int,
    private val isShowing: () -> Boolean,
) {
    private val main = Handler(Looper.getMainLooper())
    private var popup: AlertDialog? = null
    private var guide: Guide? = null
    private val text = kit.label(14f, MonitorColors.DIM, activity.getString(why)).apply { setPadding(0, kit.dp(6), 0, kit.dp(12)) }

    /** Sent you somewhere (a store, the settings) and expects you back. */
    var awaited = false
        private set

    /** The part of the page with the two buttons. */
    val view: View = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(0, kit.dp(18), 0, kit.dp(12))
        addView(kit.label(18f, MonitorColors.INK, activity.getString(title)))
        addView(text)
        addView(kit.button(activity.getString(R.string.mon_via_computer), ::showComputerWay), buttonParams())
        addView(kit.button(activity.getString(R.string.mon_via_shizuku), ::startThroughShizuku), buttonParams())
    }

    private fun buttonParams() = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = kit.dp(10) }

    /** Has something changed out there? */
    fun update() {
        guide?.update()
    }

    fun dismiss() {
        popup?.dismiss()
    }

    /** You're back, whichever way. */
    fun arrived() {
        awaited = false
    }

    /** Straight on if Shizuku is running; otherwise step by step until it is. */
    private fun startThroughShizuku() {
        when (HelperStarter.shizuku(activity)) {
            HelperStarter.ShizukuState.NOT_INSTALLED, HelperStarter.ShizukuState.NOT_RUNNING -> showShizukuGuide()
            else -> {
                text.text = activity.getString(R.string.mon_starting)
                HelperStarter.startThroughShizuku(activity) { ok ->
                    if (!isShowing()) return@startThroughShizuku
                    if (ok) {
                        store.helperViaShizuku = true
                        // It's on its way; if it doesn't arrive, go back to explaining.
                        main.postDelayed({
                            if (isShowing() && !HelperClient.connected) {
                                text.text = activity.getString(why)
                                startFailed()
                            }
                        }, 15_000)
                    } else {
                        text.text = activity.getString(why)
                        if (HelperStarter.shizuku(activity) == HelperStarter.ShizukuState.READY) startFailed() else {
                            problem(
                                activity.getString(R.string.mon_shizuku_denied),
                                R.string.mon_try_again to ::startThroughShizuku,
                                R.string.mon_open_shizuku to ::openShizuku,
                            )
                        }
                    }
                }
            }
        }
    }

    private fun startFailed() = problem(
        activity.getString(R.string.mon_start_failed),
        R.string.mon_try_again to ::startThroughShizuku,
        R.string.mon_via_computer to ::showComputerWay,
    )

    private fun openShizuku() {
        // An app that is switched off can't be opened, but its settings can, and there it's switched on again.
        leave(
            activity.packageManager.getLaunchIntentForPackage(HelperStarter.SHIZUKU_PACKAGE)
                ?: Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", HelperStarter.SHIZUKU_PACKAGE, null)),
        )
    }

    private fun showShizukuGuide() {
        val developer = { Guide.developerOptionsOn(activity) }
        showGuide(
            AlertDialog.Builder(activity, dialogTheme).setTitle(R.string.mon_via_shizuku).setNegativeButton(R.string.back, null),
            state = { HelperStarter.shizuku(activity) to developer() },
        ) {
            val shizuku = HelperStarter.shizuku(activity)
            val installed = shizuku != HelperStarter.ShizukuState.NOT_INSTALLED
            val running = installed && shizuku != HelperStarter.ShizukuState.NOT_RUNNING
            paragraph(activity.getString(R.string.mon_sz_intro))
            step(1, R.string.mon_sz_install, done = installed, current = !installed) {
                buttons(*Guide.shizukuSources(activity).map { (name, intent) -> name to { go(intent) } }.toTypedArray())
            }
            step(2, R.string.mon_sz_start, done = running, current = installed && !running) {
                if (developer()) {
                    paragraph(activity.getString(R.string.mon_sz_start_how))
                    buttons(activity.getString(R.string.mon_open_shizuku) to ::openShizuku)
                } else {
                    developerOptions()
                }
            }
            step(3, R.string.mon_sz_allow, done = false, current = running) {
                paragraph(activity.getString(R.string.mon_sz_allow_how))
                buttons(activity.getString(R.string.mon_sz_allow_button) to {
                    popup?.dismiss()
                    startThroughShizuku()
                })
            }
        }
    }

    /** Hidden until you tap a number seven times, which is hard to guess. */
    private fun Guide.developerOptions() {
        paragraph(activity.getString(R.string.mon_dev_off))
        buttons(activity.getString(R.string.mon_about_phone) to { go(Intent(Settings.ACTION_DEVICE_INFO_SETTINGS)) })
    }

    private fun showComputerWay() {
        val builder = AlertDialog.Builder(activity, dialogTheme)
            .setTitle(R.string.mon_via_computer)
            .setNegativeButton(R.string.back, null)
            .setNeutralButton(R.string.mon_share) { _, _ ->
                val send = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, HelperStarter.command)
                activity.startActivity(Intent.createChooser(send, null))
            }
            .setPositiveButton(R.string.di_copy, null)
        val d = showGuide(builder, state = { Guide.developerOptionsOn(activity) to Guide.usbDebuggingOn(activity) }) {
            when {
                !Guide.developerOptionsOn(activity) -> developerOptions()
                !Guide.usbDebuggingOn(activity) -> {
                    paragraph(activity.getString(R.string.mon_usb_off))
                    buttons(activity.getString(R.string.mon_dev_open) to { go(Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS)) })
                }
            }
            paragraph(activity.getString(R.string.mon_computer_text))
            code(HelperStarter.command)
            paragraph(activity.getString(R.string.mon_computer_after))
            paragraph(activity.getString(R.string.mon_computer_tip))
            paragraph(activity.getString(R.string.mon_get_adb, "developer.android.com/tools/releases/platform-tools"))
        }
        // Copying shouldn't close the page.
        d.getButton(AlertDialog.BUTTON_POSITIVE)?.setOnClickListener {
            activity.getSystemService(ClipboardManager::class.java)
                ?.setPrimaryClip(ClipData.newPlainText(activity.getString(R.string.mon_title), HelperStarter.command))
        }
    }

    private fun showGuide(builder: AlertDialog.Builder, state: () -> Any, fill: Guide.() -> Unit): AlertDialog {
        popup?.dismiss()
        val g = Guide(activity, builder, ::leave, state, fill)
        guide = g
        popup = g.dialog
        return g.dialog
    }

    /** Off to the store, the settings or Shizuku. The screen stays as it is, even if you come back with the Home button. */
    private fun leave(intent: Intent) {
        try {
            activity.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            awaited = true
        } catch (e: RuntimeException) {
            Toast.makeText(activity, R.string.nothing_can_open, Toast.LENGTH_SHORT).show()
        }
    }

    /** Something didn't work: says so, and offers what to do about it. */
    private fun problem(text: String, first: Pair<Int, () -> Unit>, second: Pair<Int, () -> Unit>? = null) {
        popup?.dismiss()
        val builder = AlertDialog.Builder(activity, dialogTheme).setMessage(text).setNegativeButton(R.string.back, null)
            .setPositiveButton(first.first) { _, _ -> first.second() }
        second?.let { (label, action) -> builder.setNeutralButton(label) { _, _ -> action() } }
        popup = builder.show()
    }
}
