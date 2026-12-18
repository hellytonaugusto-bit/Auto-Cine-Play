package com.autocine.player.receiver

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.provider.Settings
import com.autocine.player.MainActivity
import com.autocine.player.data.PreferencesManager
import com.autocine.player.service.VideoPlaybackService

/**
 * Inicializa automaticamente o VIDEON quando a central multimídia é ligada
 * (Cold Boot, QuickBoot ACC da Essgoo/AC8227L, alimentação ACC ou montagem do Pen Drive),
 * caso a opção "Iniciar com a Multimídia" esteja ativada nas Configurações.
 */
class BootReceiver : BroadcastReceiver() {

    companion object {
        private val BOOT_AND_ACC_ACTIONS = setOf(
            Intent.ACTION_BOOT_COMPLETED,
            Intent.ACTION_LOCKED_BOOT_COMPLETED,
            "android.intent.action.QUICKBOOT_POWERON",
            "com.htc.intent.action.QUICKBOOT_POWERON",
            "autochips.intent.action.QB_POWERON",
            "com.autochips.action.QB_POWERON",
            "com.xyauto.broadcast.ACC_ON",
            "com.atc.action.ACC_ON",
            "android.intent.action.ACC_ON",
            "com.car.acc.on",
            Intent.ACTION_POWER_CONNECTED,
            Intent.ACTION_MEDIA_MOUNTED,
            Intent.ACTION_MY_PACKAGE_REPLACED
        )
    }

    override fun onReceive(context: Context?, intent: Intent?) {
        val ctx = context ?: return
        val action = intent?.action ?: return
        if (action !in BOOT_AND_ACC_ACTIONS) return

        // Leitura síncrona compatível com Direct Boot / Cold Boot
        val prefs = PreferencesManager(ctx)
        if (!prefs.isStartOnBootEnabledSync()) return

        // 1) Inicia o Foreground Service com agendamento escalonado (3.5s) para ganhar foco
        //    depois que o launcher da central Essgoo terminar de carregar e o USB montar.
        runCatching {
            VideoPlaybackService.startForBootAutoLaunch(ctx, action)
        }

        // 2) Se a permissão "Sobrepor Apps" (SYSTEM_ALERT_WINDOW) estiver concedida,
        //    também tenta abrir imediatamente como garantia extra.
        if (runCatching { Settings.canDrawOverlays(ctx) }.getOrDefault(false)) {
            runCatching {
                val launchIntent = Intent(ctx, MainActivity::class.java).apply {
                    addFlags(
                        Intent.FLAG_ACTIVITY_NEW_TASK or
                            Intent.FLAG_ACTIVITY_SINGLE_TOP or
                            Intent.FLAG_ACTIVITY_CLEAR_TOP or
                            Intent.FLAG_ACTIVITY_REORDER_TO_FRONT
                    )
                    putExtra("launched_from_boot", true)
                }
                ctx.startActivity(launchIntent)
            }
        }
    }
}
