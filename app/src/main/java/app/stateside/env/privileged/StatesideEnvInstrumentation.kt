package app.stateside.env.privileged

import android.app.Activity
import android.app.Instrumentation
import android.app.UiAutomation
import android.os.Bundle
import app.stateside.env.StatesideApp
import app.stateside.env.data.UserPrefsRepository
import app.stateside.env.model.CoreSuiteApp
import app.stateside.env.model.TimezoneMode
import app.stateside.env.model.UsCarrierPreset
import app.stateside.env.model.UsTimezonePreset
import app.stateside.env.timezone.CompanionTzSessionState
import app.stateside.env.timezone.CompanionTimezoneService
import org.lsposed.hiddenapibypass.HiddenApiBypass

/**
 * 美境（Stateside）单进程一体化特权批处理入口：
 * 运行在 app.stateside.env 自身进程 UID 下，借用 UiAutomation.adoptShellPermissionIdentity() 一次性完成：
 * 1. 双卡美国运营商 (US) 覆盖与读回核验；
 * 2. TikTok、X、Claude、Claude Duet、ChatGPT、Muse 及扩展应用组设为美国英语 en-US（并还原已取消勾选的应用）；
 * 3. 美区全局时区或单应用动态伴随时区切换与原时区归位。
 */
class StatesideEnvInstrumentation : Instrumentation() {

    private var arguments: Bundle = Bundle.EMPTY

    override fun onCreate(arguments: Bundle?) {
        super.onCreate(arguments)
        this.arguments = arguments ?: Bundle.EMPTY
        runCatching { HiddenApiBypass.addHiddenApiExemptions("L") }
        start()
    }

    override fun onStart() {
        super.onStart()
        val ctx = targetContext
        val actionName = arguments.getString("action", PrivilegedAction.APPLY_US_ENV.name)
        val action = runCatching { PrivilegedAction.valueOf(actionName) }
            .getOrDefault(PrivilegedAction.APPLY_US_ENV)
        val carrierArg = arguments.getString("carrier_id")?.takeIf { it.isNotBlank() }
        val cliCarrier = carrierArg?.let { UsCarrierPreset.fromId(it) }
        val cliSlot0Label = arguments.getString("slot0_label")
        val cliSlot1Label = arguments.getString("slot1_label")
        val explicitZoneArg = arguments.getString("tz_id")?.takeIf { it.isNotBlank() }
        val repo = UserPrefsRepository(ctx)
        val savedSettings = repo.settings.value
        val rawTargetArg = arguments.getString("target_pkgs")
        val targetPkgs = when {
            rawTargetArg == TOKEN_EMPTY_TARGET_PKGS -> emptyList()
            !rawTargetArg.isNullOrBlank() -> rawTargetArg
                .split(',')
                .map { it.trim() }
                .filter { it.isNotEmpty() }
            action == PrivilegedAction.RESTORE_CN_DEFAULT ->
                (CoreSuiteApp.ALL_BUILTIN_PACKAGES +
                    savedSettings.extraEnglishPackages +
                    savedSettings.confirmedEnglishPackages).distinct()
            else -> savedSettings.effectiveEnglishPackages()
        }

        var uiAutomation: UiAutomation? = null
        val report = try {
            uiAutomation = runCatching {
                getUiAutomation(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)
            }.getOrNull()

            if (uiAutomation == null) {
                clearBrokenUiAutomationField()
                error("系统拒绝建立 UiAutomation 特权委托通道，请在开发者选项中开启「USB 调试（安全设置）」或检查无线调试状态后重试")
            }

            uiAutomation.adoptShellPermissionIdentity()
            TimezoneOverrideEngine.grantUsageStatsAppOpToSelf(ctx)

            when (action) {
                PrivilegedAction.APPLY_US_ENV -> {
                    val simResults = SimRegionOverrideEngine.applyUsCarrierToAllSims(
                        context = ctx,
                        settings = savedSettings,
                        cliCarrierOverride = cliCarrier,
                        cliSlot0Label = cliSlot0Label,
                        cliSlot1Label = cliSlot1Label
                    )
                    val updatedPkgs = AppEnglishLocaleEngine.applyUsEnglishToPackages(
                        context = ctx,
                        candidatePackages = targetPkgs,
                        forceStopAfterApply = true
                    )
                    val staleConfirmedPkgs = (savedSettings.confirmedEnglishPackages - targetPkgs.toSet())
                        .filter { it.isNotBlank() }
                    val resetDeselectedPkgs = if (staleConfirmedPkgs.isNotEmpty()) {
                        AppEnglishLocaleEngine.resetPackagesToSystemDefault(
                            context = ctx,
                            candidatePackages = staleConfirmedPkgs
                        )
                    } else {
                        emptyList()
                    }

                    val tzTail = when {
                        explicitZoneArg != null -> {
                            val tzRes = TimezoneOverrideEngine.applyUsTimezone(ctx, repo, explicitZoneArg)
                            if (tzRes.success) " · 伴随时区已切至 ${tzRes.activeZoneId}" else ""
                        }
                        savedSettings.timezoneMode == TimezoneMode.GLOBAL_US -> {
                            val targetZone = savedSettings.selectedUsTimezone.zoneId
                            val tzRes = TimezoneOverrideEngine.applyUsTimezone(ctx, repo, targetZone)
                            if (tzRes.success) " · 全局时区已切至 ${savedSettings.selectedUsTimezone.cityLabel}" else ""
                        }
                        savedSettings.isTimezoneOverridden &&
                            CompanionTimezoneService.sessionState.value is CompanionTzSessionState.Idle -> {
                            // 若用户已从全局时区切回“保持本机”或开机自愈时无伴随会话，自动将残留的美区时区归位
                            TimezoneOverrideEngine.restoreHomeTimezone(ctx, repo)
                            ""
                        }
                        else -> ""
                    }

                    val hasNoSim = simResults.isEmpty()
                    val allSimsOk = simResults.isNotEmpty() && simResults.all { it.success }
                    val firstError = simResults.firstOrNull { !it.success }?.error.orEmpty()

                    val carrierSummary = simResults.joinToString(" / ") {
                        "卡${it.slotIndex + 1}:${it.currentCarrierName}"
                    }
                    val resetTail = if (resetDeselectedPkgs.isNotEmpty()) {
                        "，已还原 ${resetDeselectedPkgs.size} 款已停用应用"
                    } else {
                        ""
                    }
                    val summary = when {
                        hasNoSim -> "无插卡模式就绪，已将 ${updatedPkgs.size} 款应用锁定为美式英语$resetTail$tzTail"
                        allSimsOk -> {
                            "已将 ${simResults.size} 张电话卡设为美国区域 ($carrierSummary)，驱动 ${updatedPkgs.size} 款英语应用$resetTail$tzTail"
                        }
                        else -> "部分卡槽覆盖未通过：$firstError"
                    }

                    EnvExecutionReport(
                        action = action,
                        overallSuccess = hasNoSim || allSimsOk,
                        simOutcomes = simResults,
                        updatedEnglishPackages = updatedPkgs,
                        resetDefaultPackages = resetDeselectedPkgs,
                        summaryText = summary,
                        errorMessage = if (hasNoSim || allSimsOk) "" else firstError
                    )
                }

                PrivilegedAction.RESTORE_CN_DEFAULT -> {
                    val simResults = SimRegionOverrideEngine.restoreAllSimsToRealCountry(ctx, savedSettings)
                    val resetPkgs = AppEnglishLocaleEngine.resetPackagesToSystemDefault(
                        context = ctx,
                        candidatePackages = targetPkgs
                    )
                    TimezoneOverrideEngine.restoreHomeTimezone(ctx, repo)
                    CompanionTimezoneService.stopQuietly(ctx)

                    val ok = simResults.all { it.success }
                    val firstErr = simResults.firstOrNull { !it.success }?.error.orEmpty()

                    EnvExecutionReport(
                        action = action,
                        overallSuccess = ok,
                        simOutcomes = simResults,
                        updatedEnglishPackages = resetPkgs,
                        resetDefaultPackages = resetPkgs,
                        summaryText = "已恢复电话卡真实归属地、原机时区，并将 ${resetPkgs.size} 款应用还原为跟随系统中文",
                        errorMessage = firstErr
                    )
                }

                PrivilegedAction.SWITCH_US_TIMEZONE -> {
                    val zoneToApply = explicitZoneArg ?: savedSettings.selectedUsTimezone.zoneId
                    val matchedPreset = UsTimezonePreset.entries.firstOrNull {
                        it.zoneId.equals(zoneToApply, ignoreCase = true)
                    }
                    val zoneDisplay = matchedPreset?.chipLabel ?: zoneToApply
                    val tzRes = TimezoneOverrideEngine.applyUsTimezone(ctx, repo, zoneToApply)
                    EnvExecutionReport(
                        action = action,
                        overallSuccess = tzRes.success,
                        simOutcomes = emptyList(),
                        updatedEnglishPackages = emptyList(),
                        summaryText = if (tzRes.success) {
                            "系统时区已切换至 $zoneDisplay"
                        } else {
                            "切换美区时区失败"
                        },
                        errorMessage = tzRes.error
                    )
                }

                PrivilegedAction.RESTORE_HOME_TIMEZONE -> {
                    val tzRes = TimezoneOverrideEngine.restoreHomeTimezone(ctx, repo)
                    EnvExecutionReport(
                        action = action,
                        overallSuccess = tzRes.success,
                        simOutcomes = emptyList(),
                        updatedEnglishPackages = emptyList(),
                        summaryText = if (tzRes.success) {
                            "已自动归位原时区 (${tzRes.activeZoneId})"
                        } else {
                            "归位原时区失败"
                        },
                        errorMessage = tzRes.error
                    )
                }
            }
        } catch (t: Throwable) {
            val root = generateSequence(t) { it.cause }.last()
            EnvExecutionReport(
                action = action,
                overallSuccess = false,
                simOutcomes = emptyList(),
                updatedEnglishPackages = emptyList(),
                summaryText = "美境特权执行异常",
                errorMessage = "${root.javaClass.simpleName}: ${root.message ?: "未知错误"}"
            )
        } finally {
            runCatching { uiAutomation?.dropShellPermissionIdentity() }
        }

        if (report.overallSuccess) {
            runCatching {
                when (action) {
                    PrivilegedAction.APPLY_US_ENV -> repo.recordAppliedSuccess(
                        updatedEnglishPackages = report.updatedEnglishPackages,
                        resetDefaultPackages = report.resetDefaultPackages
                    )
                    PrivilegedAction.RESTORE_CN_DEFAULT -> repo.recordRestoredDefault()
                    PrivilegedAction.SWITCH_US_TIMEZONE,
                    PrivilegedAction.RESTORE_HOME_TIMEZONE -> Unit
                }
                StatesideApp.instance.prefs.reload()
            }
        }

        PrivilegedResultBus.publish(ctx, report)

        val resultBundle = Bundle().apply {
            putBoolean("overallSuccess", report.overallSuccess)
            putString("summary", report.summaryText)
            putString("error", report.errorMessage)
        }
        runCatching {
            finish(if (report.overallSuccess) Activity.RESULT_OK else Activity.RESULT_CANCELED, resultBundle)
        }.onFailure {
            clearBrokenUiAutomationField()
            runCatching {
                finish(if (report.overallSuccess) Activity.RESULT_OK else Activity.RESULT_CANCELED, resultBundle)
            }
        }
    }

    private fun clearBrokenUiAutomationField() {
        runCatching {
            val field = Instrumentation::class.java.getDeclaredField("mUiAutomation")
            field.isAccessible = true
            field.set(this, null)
        }
    }

    companion object {
        const val TOKEN_EMPTY_TARGET_PKGS = "__NONE__"
    }
}
