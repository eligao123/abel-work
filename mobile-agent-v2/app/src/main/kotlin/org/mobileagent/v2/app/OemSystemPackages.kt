package org.mobileagent.v2.app

/**
 * Central registry of stock system app and input method package names across AOSP/Google,
 * Samsung, Xiaomi (MIUI/HyperOS), OPPO/OnePlus (ColorOS), vivo/iQOO (OriginOS),
 * Huawei (HarmonyOS/EMUI) and HONOR (MagicOS).
 */
object OemSystemPackages {

    /** Packages that can act as the system package installer and must never be launched directly. */
    val PACKAGE_INSTALLER_PACKAGES: List<String> = listOf(
        "com.android.packageinstaller",
        "com.google.android.packageinstaller",
        "com.samsung.android.packageinstaller",
        "com.miui.packageinstaller",
        "com.oplus.appdetail",
        "com.coloros.appmanager",
        "com.vivo.appfilter",
        "com.huawei.appmarket",
        "com.huawei.systemmanager",
        "com.hihonor.appmarket",
        "com.hihonor.systemmanager",
    ).distinct()

    val CONTACTS_PACKAGES: List<String> = listOf(
        "com.samsung.android.app.contacts",
        "com.google.android.contacts",
        "com.android.contacts",
        "com.miui.contacts",
        "com.huawei.contacts",
        "com.hihonor.contacts",
        "com.oplus.contacts",
        "com.coloros.contacts",
        "com.vivo.contacts",
        "com.oppo.contacts",
        "com.iqoo.contacts",
    ).distinct()

    val SMS_PACKAGES: List<String> = listOf(
        "com.samsung.android.messaging",
        "com.google.android.apps.messaging",
        "com.android.mms",
        "com.miui.mms",
        "com.android.messages",
        "com.coloros.mms",
        "com.oplus.mms",
        "com.vivo.mms",
        "com.vivo.message",
        "com.huawei.mms",
        "com.huawei.message",
        "com.huawei.hmos.messages",
        "com.hihonor.mms",
        "com.hihonor.messaging",
    ).distinct()

    val DIALER_PACKAGES: List<String> = listOf(
        "com.samsung.android.dialer",
        "com.google.android.dialer",
        "com.android.dialer",
        "com.android.contacts",
        "com.miui.dialer",
        "com.coloros.dialer",
        "com.coloros.contacts",
        "com.oplus.dialer",
        "com.oplus.contacts",
        "com.vivo.dialer",
        "com.vivo.contacts",
        "com.huawei.contacts",
        "com.huawei.dialer",
        "com.hihonor.contacts",
        "com.hihonor.dialer",
    ).distinct()

    val CALCULATOR_PACKAGES: List<String> = listOf(
        "com.sec.android.app.popupcalculator",
        "com.google.android.calculator",
        "com.android.calculator2",
        "com.miui.calculator",
        "com.coloros.calculator",
        "com.oplus.calculator",
        "com.vivo.calculator",
        "com.huawei.calculator",
        "com.huawei.hmos.calculator",
        "com.hihonor.calculator",
    ).distinct()

    val CLOCK_PACKAGES: List<String> = listOf(
        "com.sec.android.app.clockpackage",
        "com.google.android.deskclock",
        "com.android.deskclock",
        "com.miui.clock",
        "com.coloros.alarmclock",
        "com.oplus.alarmclock",
        "com.vivo.alarmclock",
        "com.huawei.deskclock",
        "com.huawei.hmos.clock",
        "com.hihonor.deskclock",
    ).distinct()

    val CAMERA_PACKAGES: List<String> = listOf(
        "com.sec.android.app.camera",
        "com.android.camera2",
        "com.google.android.GoogleCamera",
        "com.android.camera",
        "com.miui.camera",
        "com.oplus.camera",
        "com.coloros.camera",
        "com.vivo.camera",
        "com.huawei.camera",
        "com.huawei.hmos.camera",
        "com.hihonor.camera",
        "com.honor.camera",
    ).distinct()

    val GALLERY_PACKAGES: List<String> = listOf(
        "com.sec.android.gallery3d",
        "com.google.android.apps.photos",
        "com.miui.gallery",
        "com.huawei.photos",
        "com.coloros.gallery3d",
        "com.vivo.gallery",
        "com.android.gallery3d",
        "com.huawei.hmos.photos",
        "com.hihonor.photos",
        "com.oplus.gallery",
    ).distinct()

    val BROWSER_PACKAGES: List<String> = listOf(
        "com.android.chrome",
        "com.sec.android.app.sbrowser",
        "com.android.browser",
        "com.miui.browser",
        "com.heytap.browser",
        "com.coloros.browser",
        "com.vivo.browser",
        "com.huawei.browser",
        "com.huawei.hmos.browser",
        "com.hihonor.browser",
    ).distinct()

    val RECORDER_PACKAGES: List<String> = listOf(
        "com.sec.android.app.voicenote",
        "com.android.soundrecorder",
        "com.miui.soundrecorder",
        "com.coloros.soundrecorder",
        "com.oplus.soundrecorder",
        "com.oneplus.soundrecorder",
        "com.vivo.soundrecorder",
        "com.huawei.soundrecorder",
        "com.huawei.hmos.soundrecorder",
        "com.hihonor.soundrecorder",
        "com.google.android.apps.recorder",
    ).distinct()

    /** Mainstream, Chinese OEM-customized, and vendor preinstalled input method packages. */
    val IME_PACKAGES: Set<String> = linkedSetOf(
        "com.samsung.android.honeyboard",
        "com.sec.android.inputmethod",
        "com.google.android.inputmethod.latin",
        "com.android.inputmethod.latin",
        "com.sohu.inputmethod.sogou",
        "com.sohu.inputmethod.sogou.xiaomi",
        "com.sohu.inputmethod.sogou.huawei",
        "com.sohu.inputmethod.sogou.oppo",
        "com.sohu.inputmethod.sogou.vivo",
        "com.sohu.inputmethod.sogou.oem",
        "com.sohu.inputmethod.sogou.oplus",
        "com.baidu.input",
        "com.baidu.input_huawei",
        "com.baidu.input_mi",
        "com.baidu.input_oppo",
        "com.baidu.input_vivo",
        "com.baidu.input_honor",
        "com.baidu.input_oem",
        "com.baidu.input_xiaomi",
        "com.iflytek.inputmethod",
        "com.iflytek.inputmethod.miui",
        "com.iflytek.inputmethod.huawei",
        "com.iflytek.inputmethod.oem",
        "com.iflytek.inputmethod.xiaomi",
        "com.tencent.wetype",
        "com.tencent.qqpinyin",
        "com.huawei.ohos.inputmethod",
        "com.hihonor.inputmethod",
        "com.honor.inputmethod",
        "com.miui.inputmethod",
        "com.coloros.inputmethod",
        "com.oplus.inputmethod",
        "com.vivo.inputmethod",
        "com.vivo.inputmethod.jovi",
    )

    val CORE_SYSTEM_APP_CANDIDATES: Map<String, List<String>> = linkedMapOf(
        "contacts" to CONTACTS_PACKAGES,
        "sms" to SMS_PACKAGES,
        "dialer" to DIALER_PACKAGES,
        "calculator" to CALCULATOR_PACKAGES,
        "clock" to CLOCK_PACKAGES,
        "camera" to CAMERA_PACKAGES,
        "gallery" to GALLERY_PACKAGES,
        "browser" to BROWSER_PACKAGES,
    )

    fun isImePackage(packageName: String): Boolean = packageName.trim() in IME_PACKAGES
}
