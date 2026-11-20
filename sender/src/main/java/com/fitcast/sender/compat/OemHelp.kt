package com.fitcast.sender.compat

import android.os.Build

// Manufacturer-specific "keep the app running" instructions (see dontkillmyapp.com)
object OemHelp {
    data class Help(val vendorName: String, val steps: List<String>, val url: String)

    fun forThisDevice(): Help = forManufacturer(Build.MANUFACTURER)

    fun forManufacturer(manufacturer: String): Help {
        val m = manufacturer.lowercase()
        return when {
            m.contains("samsung") -> Help(
                "Samsung",
                listOf(
                    "Settings → Apps → FitCast → Battery → choose \"Unrestricted\".",
                    "Settings → Battery → Background usage limits → make sure FitCast is NOT in \"Sleeping apps\" or \"Deep sleeping apps\".",
                    "Turn off \"Put unused apps to sleep\" on the same screen if FitCast keeps stopping.",
                ),
                "https://dontkillmyapp.com/samsung",
            )
            m.contains("xiaomi") || m.contains("redmi") || m.contains("poco") -> Help(
                "Xiaomi / Redmi / POCO",
                listOf(
                    "Settings → Apps → Manage apps → FitCast → Autostart: ON.",
                    "Same screen → Battery saver → \"No restrictions\".",
                    "Open Recent apps, long-press FitCast and tap the lock icon so it isn't cleared.",
                ),
                "https://dontkillmyapp.com/xiaomi",
            )
            m.contains("oppo") || m.contains("realme") || m.contains("oneplus") -> Help(
                "OPPO / realme / OnePlus",
                listOf(
                    "Settings → Apps → App management → FitCast → Battery usage → allow background activity and auto launch.",
                    "Settings → Battery → turn off \"Optimise battery use\" for FitCast (wording varies by version).",
                    "Lock FitCast in Recent apps (long-press its card → Lock).",
                ),
                if (m.contains("oneplus")) "https://dontkillmyapp.com/oneplus" else "https://dontkillmyapp.com/oppo",
            )
            m.contains("vivo") || m.contains("iqoo") -> Help(
                "vivo / iQOO",
                listOf(
                    "Settings → Battery → Background power consumption management → FitCast → Allow.",
                    "i Manager → App manager → Autostart manager → enable FitCast.",
                    "Lock FitCast in Recent apps.",
                ),
                "https://dontkillmyapp.com/vivo",
            )
            m.contains("huawei") || m.contains("honor") -> Help(
                "Huawei / Honor",
                listOf(
                    "Settings → Battery → App launch → FitCast → Manage manually, enable all three switches.",
                    "Lock FitCast in Recent apps.",
                ),
                "https://dontkillmyapp.com/huawei",
            )
            m.contains("tecno") || m.contains("infinix") || m.contains("itel") || m.contains("transsion") -> Help(
                "Tecno / Infinix / itel",
                listOf(
                    "Phone Master (or Settings → Battery) → App launch / Auto-start management → allow FitCast.",
                    "Settings → Battery → turn off power saving restrictions for FitCast.",
                    "Lock FitCast in Recent apps (pull down on its card or tap the lock).",
                ),
                "https://dontkillmyapp.com/",
            )
            m.contains("motorola") || m.contains("lenovo") -> Help(
                "Motorola",
                listOf(
                    "Settings → Apps → FitCast → App battery usage → \"Unrestricted\" (or allow background usage).",
                ),
                "https://dontkillmyapp.com/motorola",
            )
            m.contains("nokia") || m.contains("hmd") -> Help(
                "Nokia",
                listOf(
                    "Settings → Apps → FitCast → Advanced → Battery → \"Unrestricted\" / don't optimise.",
                    "Older Nokia models: disable \"Battery protection\" / Evenwell power saving for FitCast.",
                ),
                "https://dontkillmyapp.com/nokia",
            )
            m.contains("google") -> Help(
                "Google Pixel",
                listOf("Settings → Apps → FitCast → App battery usage → \"Unrestricted\"."),
                "https://dontkillmyapp.com/google",
            )
            else -> Help(
                manufacturer.replaceFirstChar { it.uppercase() },
                listOf(
                    "Settings → Apps → FitCast → Battery → \"Unrestricted\" / \"Don't optimise\".",
                    "If your phone has an auto-start or app-launch manager, allow FitCast there.",
                    "Lock FitCast in the Recent apps screen if your launcher supports it.",
                ),
                "https://dontkillmyapp.com/",
            )
        }
    }
}
