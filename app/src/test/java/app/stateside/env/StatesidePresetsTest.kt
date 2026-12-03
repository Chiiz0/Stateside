package app.stateside.env

import app.stateside.env.data.UserSettings
import app.stateside.env.model.AppThemeMode
import app.stateside.env.model.CoreSuiteApp
import app.stateside.env.model.MccIsoResolver
import app.stateside.env.model.PairingInputParser
import app.stateside.env.model.StatesideDefaults
import app.stateside.env.model.TimezoneMode
import app.stateside.env.model.UsCarrierPreset
import app.stateside.env.model.UsTimezonePreset
import app.stateside.env.update.AppUpdateChecker
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class StatesidePresetsTest {

    @Test
    fun allSixCoreAppsAreEnabledByDefault() {
        assertEquals(6, CoreSuiteApp.entries.size)
        val targets = StatesideDefaults.buildTargetEnglishPackages(
            disabledSuiteIds = emptySet(),
            extraPackages = emptySet()
        )
        assertTrue(targets.contains("com.zhiliaoapp.musically"))
        assertTrue(targets.contains("com.zhiliaoapp.musically.go"))
        assertTrue(targets.contains("com.twitter.android"))
        assertTrue(targets.contains("com.anthropic.claude"))
        assertTrue(targets.contains("com.anthropic.aibo"))
        assertTrue(targets.contains("com.openai.chatgpt"))
        assertTrue(targets.contains("com.facebook.aura"))
    }

    @Test
    fun disablingCoreAppIsNotOverriddenByLegacyExtraListAndSanitizesShellChars() {
        val targets = StatesideDefaults.buildTargetEnglishPackages(
            disabledSuiteIds = setOf(CoreSuiteApp.X_TWITTER.id, CoreSuiteApp.MUSE.id),
            extraPackages = setOf(
                "com.facebook.aura", // 旧版遗留在扩展列表中的内置包名应自动忽略，尊重核心开关关闭态
                "com.reddit.frontpage",
                "bad;rm -rf"
            )
        )
        assertFalse(targets.contains("com.twitter.android"))
        assertFalse(targets.contains("com.facebook.aura"))
        assertTrue(targets.contains("com.anthropic.claude"))
        assertTrue(targets.contains("com.anthropic.aibo"))
        assertTrue(targets.contains("com.openai.chatgpt"))
        assertTrue(targets.contains("com.reddit.frontpage"))
        assertFalse(targets.contains("bad;rm -rf"))

        assertTrue(StatesideDefaults.isValidTimezoneId("America/Los_Angeles"))
        assertFalse(StatesideDefaults.isValidTimezoneId("America/Los_Angeles'; reboot #"))
    }

    @Test
    fun chinaMccCarrierNameAndUsPresetVerifyCleanly() {
        assertEquals("cn", MccIsoResolver.resolveRealIsoFromMccMnc("46000"))
        assertEquals("中国移动", MccIsoResolver.resolveCarrierDisplayName("46000"))
        assertEquals("中国联通", MccIsoResolver.resolveCarrierDisplayName("46001"))
        assertEquals("中国电信", MccIsoResolver.resolveCarrierDisplayName("46011"))
        assertEquals("中国广电", MccIsoResolver.resolveCarrierDisplayName("46015"))
        val preset = UsCarrierPreset.fromId(null)
        assertEquals(UsCarrierPreset.US_KEEP_CARRIER, preset)
        assertTrue(preset.keepsOriginalCarrierName)
        assertEquals("", preset.carrierNameOverride)
        assertEquals("us", preset.countryIso)
        assertEquals(UsCarrierPreset.TMOBILE, UsCarrierPreset.fromId("tmobile_us"))
        assertFalse(UsCarrierPreset.TMOBILE.keepsOriginalCarrierName)
        assertEquals("en-US", StatesideDefaults.US_ENGLISH_TAG)

        // 验证分卡独立显示名解析（如卡1单独设为 X，卡2跟随默认保持原运营商）
        val perSlotSettings = UserSettings(
            selectedCarrier = UsCarrierPreset.US_KEEP_CARRIER,
            slot0DisplayOverride = "X",
            slot1DisplayOverride = ""
        )
        assertEquals("X", perSlotSettings.resolveTargetCarrierLabelForSlot(0))
        assertNull(perSlotSettings.resolveTargetCarrierLabelForSlot(1))

        assertEquals(AppThemeMode.SYSTEM, AppThemeMode.fromId(null))
        assertEquals(AppThemeMode.DARK, AppThemeMode.fromId("dark"))
        assertEquals(AppThemeMode.LIGHT, AppThemeMode.fromId("light"))
        assertFalse(perSlotSettings.useDynamicColor)

        assertEquals(TimezoneMode.KEEP_NATIVE, perSlotSettings.timezoneMode)
        assertEquals(UsTimezonePreset.LOS_ANGELES, perSlotSettings.selectedUsTimezone)
        assertTrue(UsTimezonePreset.isManagedUsZone("America/Los_Angeles"))
        assertFalse(UsTimezonePreset.isManagedUsZone("Asia/Shanghai"))
        assertFalse(perSlotSettings.shouldSwitchCompanionTimezoneOnLaunch("com.zhiliaoapp.musically"))

        val companionSettings = perSlotSettings.copy(timezoneMode = TimezoneMode.COMPANION_APP)
        assertTrue(companionSettings.shouldSwitchCompanionTimezoneOnLaunch("com.zhiliaoapp.musically"))
        assertFalse(companionSettings.shouldSwitchCompanionTimezoneOnLaunch("com.openai.chatgpt"))
    }

    @Test
    fun pairingInputParserSupportsMdnsAndManualPortFormats() {
        val autoMdns = PairingInputParser.parse(" 654321 ", fallbackPort = 39812)
        assertNotNull(autoMdns)
        assertEquals(39812, autoMdns!!.port)
        assertEquals("654321", autoMdns.sixDigitCode)

        val portAndCode = PairingInputParser.parse("38941 123456", fallbackPort = 0)
        assertNotNull(portAndCode)
        assertEquals(38941, portAndCode!!.port)
        assertEquals("123456", portAndCode.sixDigitCode)

        val ipPortAndCode = PairingInputParser.parse("192.168.1.25:41234 908172", fallbackPort = 0)
        assertNotNull(ipPortAndCode)
        assertEquals(41234, ipPortAndCode!!.port)
        assertEquals("908172", ipPortAndCode.sixDigitCode)

        val leadingZeroCodeFirst = PairingInputParser.parse("045123 38941", fallbackPort = 0)
        assertNotNull(leadingZeroCodeFirst)
        assertEquals(38941, leadingZeroCodeFirst!!.port)
        assertEquals("045123", leadingZeroCodeFirst.sixDigitCode)

        val ipv6PortAndCode = PairingInputParser.parse("[fe80::1%wlan0]:44775 019283", fallbackPort = 0)
        assertNotNull(ipv6PortAndCode)
        assertEquals(44775, ipv6PortAndCode!!.port)
        assertEquals("019283", ipv6PortAndCode.sixDigitCode)

        assertNull(PairingInputParser.parse("12345", fallbackPort = 39812))
        assertNull(PairingInputParser.parse("123456", fallbackPort = 0))
    }

    @Test
    fun sessionReadinessNeverFalsePositivesWithoutPhonePermission() {
        val unapplied = UserSettings(
            isAdbPaired = true,
            isStatesideDesired = false,
            appliedBootCount = -1
        )
        // 未授予电话状态权限且本次开机未执行过写入时，绝不能因 simCardsCount==0 误判为已生效
        assertFalse(
            unapplied.isReadyForCurrentSession(
                hasPrivilegeChannel = true,
                hasPhonePermission = false,
                simCardsCount = 0,
                allSimsUsSpoofed = false,
                currentBootCount = 12
            )
        )

        val appliedThisBoot = unapplied.copy(
            isStatesideDesired = true,
            appliedBootCount = 12,
            lastAppliedTimestamp = 1000L
        )
        assertTrue(
            appliedThisBoot.isReadyForCurrentSession(
                hasPrivilegeChannel = true,
                hasPhonePermission = false,
                simCardsCount = 0,
                allSimsUsSpoofed = false,
                currentBootCount = 12
            )
        )
        // 手机重启后 BOOT_COUNT 自增为 13，必须判定为待恢复
        assertFalse(
            appliedThisBoot.isReadyForCurrentSession(
                hasPrivilegeChannel = true,
                hasPhonePermission = false,
                simCardsCount = 0,
                allSimsUsSpoofed = false,
                currentBootCount = 13
            )
        )
    }

    @Test
    fun semverComparisonAndReleaseJsonParsingWorkAccurately() {
        assertFalse(AppUpdateChecker.isNewerVersion("v1.5.0", "1.5.0"))
        assertFalse(AppUpdateChecker.isNewerVersion("v1.4.0", "1.5.0"))
        assertTrue(AppUpdateChecker.isNewerVersion("v1.5.1", "1.5.0"))
        assertTrue(AppUpdateChecker.isNewerVersion("v1.6.0", "1.5.0"))
        assertTrue(AppUpdateChecker.isNewerVersion("2.0.0", "1.5.9"))
        assertFalse(AppUpdateChecker.isNewerVersion("v1.5.0-rc1", "1.5.0"))
        assertTrue(AppUpdateChecker.isNewerVersion("v1.5.0", "1.5.0-rc1"))
        assertTrue(AppUpdateChecker.isNewerVersion("v1.6.0-beta1", "1.5.0"))

        val sampleJson = """
            {
              "tag_name": "v1.6.0",
              "name": "Stateside 美境 v1.6.0",
              "body": "## 新增特性\n- 支持一键检查版本更新",
              "published_at": "2026-12-10T08:00:00Z",
              "html_url": "https://github.com/Chiiz0/Stateside/releases/tag/v1.6.0",
              "assets": [
                {
                  "name": "SHA256SUMS.txt",
                  "size": 95,
                  "browser_download_url": "https://github.com/Chiiz0/Stateside/releases/download/v1.6.0/SHA256SUMS.txt"
                },
                {
                  "name": "Stateside-v1.6.0-release.apk",
                  "size": 4718592,
                  "digest": "sha256:abcdef0123456789abcdef0123456789abcdef0123456789abcdef0123456789",
                  "browser_download_url": "https://github.com/Chiiz0/Stateside/releases/download/v1.6.0/Stateside-v1.6.0-release.apk"
                }
              ]
            }
        """.trimIndent()

        val parsed = AppUpdateChecker.parseReleaseJson(sampleJson, currentVersionName = "1.5.0")
        assertTrue(parsed.hasUpdate)
        assertEquals("v1.6.0", parsed.tagName)
        assertEquals("2026-12-10", parsed.publishedDate)
        assertEquals("Stateside-v1.6.0-release.apk", parsed.apkFileName)
        assertEquals("4.5 MB", parsed.formattedSize)
        assertEquals(
            "abcdef0123456789abcdef0123456789abcdef0123456789abcdef0123456789",
            parsed.apkSha256
        )
    }
}
