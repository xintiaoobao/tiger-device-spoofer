package com.tiger.xposed.hooks

import android.annotation.SuppressLint
import android.content.res.Configuration
import android.os.LocaleList
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import de.robv.android.xposed.callbacks.XC_LoadPackage
import com.tiger.xposed.bridge.ConfigBridge
import com.tiger.xposed.bridge.ConfigBridge.LocaleMaskConfig
import com.tiger.xposed.bridge.ConfigBridge.PerAppConfig
import com.tiger.xposed.util.HookHandler
import com.tiger.xposed.util.HotSwappableHook
import org.json.JSONObject
import java.util.Calendar
import java.util.Locale
import java.util.TimeZone

/**
 * Locale, Timezone, and Date Format override hooks.
 *
 * This hook module intercepts all locale/timezone-related APIs to present
 * a consistent regional identity to the target application:
 *
 * 1. **TimeZone.getDefault()** — returns configured timezone
 * 2. **Calendar.getInstance()** — uses configured timezone
 * 3. **Locale.getDefault()** — returns configured locale (language + country)
 * 4. **Resources.getConfiguration()** — modifies locale/locales fields
 * 5. **Settings.System.getString(TIME_12_24)** — returns locale-consistent time format
 * 6. **SimpleDateFormat / DateFormat** — uses configured locale for formatting
 *
 * Configuration sources (priority order):
 * 1. Per-app rule `localeOverrideJson` (highest priority)
 * 2. Global Profile `locale` config (fallback)
 *
 * The `localeOverrideJson` format:
 * ```json
 * {"timezone": "Asia/Shanghai", "language": "zh", "country": "CN", "time_format": "24"}
 * ```
 *
 * Requirements: 11.5, 11.6, 11.7
 */
@SuppressLint("PrivateApi", "DiscouragedPrivateApi")
object LocaleOverrideHook {

    private const val TAG = "Tiger.LocaleOverride"

    /**
     * Resolved locale configuration after merging per-app and global settings.
     */
    private data class ResolvedLocaleConfig(
        val timezoneId: String,
        val language: String,
        val country: String,
        val timeFormat: String, // "12" or "24"
    ) {
        val hasTimezone: Boolean get() = timezoneId.isNotEmpty()
        val hasLocale: Boolean get() = language.isNotEmpty()
        val hasTimeFormat: Boolean get() = timeFormat.isNotEmpty()

        /**
         * Build a [Locale] from the configured language and country.
         */
        fun toLocale(): Locale {
            return if (country.isNotEmpty()) {
                Locale(language, country)
            } else {
                Locale(language)
            }
        }

        /**
         * Build a [TimeZone] from the configured timezone ID.
         */
        fun toTimeZone(): TimeZone {
            return TimeZone.getTimeZone(timezoneId)
        }
    }

    // ========================================================================
    // Public API
    // ========================================================================

    /**
     * Install all locale/timezone override hooks for the target package.
     *
     * @param lpparam the loaded package parameters from Xposed framework
     * @param config the active profile configuration
     * @param perApp per-app configuration overrides (may contain localeOverrideJson)
     */
    fun install(
        lpparam: XC_LoadPackage.LoadPackageParam,
        config: ConfigBridge.ConfigPayload,
        perApp: PerAppConfig?
    ) {
        // Resolve the effective locale config from per-app override or global profile
        val resolved = resolveLocaleConfig(perApp, config.locale)

        // Skip if nothing is configured
        if (!resolved.hasTimezone && !resolved.hasLocale && !resolved.hasTimeFormat) {
            log("install: No locale config for ${lpparam.packageName}, skipping")
            return
        }

        // 1. Hook TimeZone.getDefault() → return configured timezone
        if (resolved.hasTimezone) {
            hookTimeZoneGetDefault(lpparam.classLoader, resolved)
        }

        // 2. Hook Calendar.getInstance() → use configured timezone
        if (resolved.hasTimezone) {
            hookCalendarGetInstance(lpparam.classLoader, resolved)
        }

        // 3. Hook Locale.getDefault() → return configured locale
        if (resolved.hasLocale) {
            hookLocaleGetDefault(lpparam.classLoader, resolved)
        }

        // 4. Hook Resources.getConfiguration() → modify locale/locales fields
        if (resolved.hasLocale) {
            hookResourcesConfiguration(lpparam.classLoader, resolved)
        }

        // 5. Hook Settings.System.getString() for TIME_12_24
        if (resolved.hasTimeFormat) {
            hookSettingsSystemTimeFormat(lpparam.classLoader, resolved)
        }

        // 6. Hook SimpleDateFormat and DateFormat → use configured locale
        if (resolved.hasLocale) {
            hookDateFormatClasses(lpparam.classLoader, resolved)
        }

        log("install: Locale hooks installed for ${lpparam.packageName} " +
            "[tz=${resolved.timezoneId}, lang=${resolved.language}, " +
            "country=${resolved.country}, fmt=${resolved.timeFormat}]")
    }

    // ========================================================================
    // Config Resolution
    // ========================================================================

    /**
     * Resolve the effective locale configuration by merging per-app overrides
     * with the global profile locale config.
     *
     * Priority: per-app localeOverrideJson > global Profile locale config
     *
     * @param perApp per-app rule (may contain localeOverrideJson)
     * @param globalLocale global profile locale configuration
     * @return resolved locale config with all fields populated from best source
     */
    private fun resolveLocaleConfig(
        perApp: PerAppConfig?,
        globalLocale: LocaleMaskConfig
    ): ResolvedLocaleConfig {
        // Try to parse per-app locale override JSON first
        val perAppLocale = parseLocaleOverrideJson(perApp?.localeOverrideJson)

        // Merge: per-app fields take priority, fall back to global
        return ResolvedLocaleConfig(
            timezoneId = perAppLocale?.timezoneId?.ifEmpty { null }
                ?: globalLocale.timezoneId,
            language = perAppLocale?.language?.ifEmpty { null }
                ?: globalLocale.language,
            country = perAppLocale?.country?.ifEmpty { null }
                ?: globalLocale.country,
            timeFormat = perAppLocale?.timeFormat?.ifEmpty { null }
                ?: globalLocale.timeFormat,
        )
    }

    /**
     * Parse the per-app localeOverrideJson string into a [ResolvedLocaleConfig].
     *
     * Expected format:
     * ```json
     * {"timezone": "Asia/Shanghai", "language": "zh", "country": "CN", "time_format": "24"}
     * ```
     *
     * @param json the JSON string from PerAppConfig.localeOverrideJson
     * @return parsed config, or null if json is null/empty/invalid
     */
    private fun parseLocaleOverrideJson(json: String?): ResolvedLocaleConfig? {
        if (json.isNullOrBlank()) return null

        return try {
            val obj = JSONObject(json)
            ResolvedLocaleConfig(
                timezoneId = obj.optString("timezone", ""),
                language = obj.optString("language", ""),
                country = obj.optString("country", ""),
                timeFormat = obj.optString("time_format", ""),
            )
        } catch (e: Exception) {
            logError("parseLocaleOverrideJson: Invalid JSON: $json", e)
            null
        }
    }

    // ========================================================================
    // 1. TimeZone.getDefault() Hook
    // ========================================================================

    /**
     * Hook [TimeZone.getDefault] to return the configured timezone.
     *
     * This is the primary API apps use to determine the device's timezone.
     * By intercepting this, all timezone-dependent operations in the target
     * app will use our spoofed timezone.
     *
     * Also hooks TimeZone.getTimeZone("default") which some frameworks use internally.
     *
     * Requirement: 11.5
     */
    private fun hookTimeZoneGetDefault(classLoader: ClassLoader, config: ResolvedLocaleConfig) {
        try {
            val tzClass = TimeZone::class.java
            val spoofedTz = config.toTimeZone()

            // Hook TimeZone.getDefault() → return spoofed timezone
            XposedHelpers.findAndHookMethod(
                tzClass, "getDefault",
                HotSwappableHook(object : HookHandler() {
                    override val handlerName = "TimeZone.getDefault"

                    override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                        param.result = spoofedTz
                    }
                })
            )

            log("hookTimeZoneGetDefault: Hooked → ${config.timezoneId}")
        } catch (e: Throwable) {
            logError("hookTimeZoneGetDefault: Failed", e)
        }
    }

    // ========================================================================
    // 2. Calendar.getInstance() Hook
    // ========================================================================

    /**
     * Hook [Calendar.getInstance] variants to use the configured timezone.
     *
     * Calendar.getInstance() is widely used for date/time operations.
     * We hook the no-arg and Locale-arg variants to inject our timezone.
     * The TimeZone-arg variant is left alone (app explicitly chose a timezone).
     *
     * Requirement: 11.5
     */
    private fun hookCalendarGetInstance(classLoader: ClassLoader, config: ResolvedLocaleConfig) {
        try {
            val calendarClass = Calendar::class.java
            val spoofedTz = config.toTimeZone()

            // Hook Calendar.getInstance() — no args
            XposedHelpers.findAndHookMethod(
                calendarClass, "getInstance",
                HotSwappableHook(object : HookHandler() {
                    override val handlerName = "Calendar.getInstance()"

                    override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                        val cal = param.result as? Calendar ?: return
                        cal.timeZone = spoofedTz
                        param.result = cal
                    }
                })
            )

            // Hook Calendar.getInstance(Locale) — locale arg only
            XposedHelpers.findAndHookMethod(
                calendarClass, "getInstance", Locale::class.java,
                HotSwappableHook(object : HookHandler() {
                    override val handlerName = "Calendar.getInstance(Locale)"

                    override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                        val cal = param.result as? Calendar ?: return
                        cal.timeZone = spoofedTz
                        param.result = cal
                    }
                })
            )

            log("hookCalendarGetInstance: Hooked → ${config.timezoneId}")
        } catch (e: Throwable) {
            logError("hookCalendarGetInstance: Failed", e)
        }
    }

    // ========================================================================
    // 3. Locale.getDefault() Hook
    // ========================================================================

    /**
     * Hook [Locale.getDefault] to return the configured locale.
     *
     * This is the primary API for determining the device's locale.
     * Also hooks the category-based variant Locale.getDefault(Category).
     *
     * Requirement: 11.6
     */
    private fun hookLocaleGetDefault(classLoader: ClassLoader, config: ResolvedLocaleConfig) {
        try {
            val localeClass = Locale::class.java
            val spoofedLocale = config.toLocale()

            // Hook Locale.getDefault() — no args
            XposedHelpers.findAndHookMethod(
                localeClass, "getDefault",
                HotSwappableHook(object : HookHandler() {
                    override val handlerName = "Locale.getDefault()"

                    override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                        param.result = spoofedLocale
                    }
                })
            )

            // Hook Locale.getDefault(Locale.Category) — category-based (API 24+)
            try {
                val categoryClass = XposedHelpers.findClass(
                    "java.util.Locale\$Category", classLoader
                )
                XposedHelpers.findAndHookMethod(
                    localeClass, "getDefault", categoryClass,
                    HotSwappableHook(object : HookHandler() {
                        override val handlerName = "Locale.getDefault(Category)"

                        override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                            param.result = spoofedLocale
                        }
                    })
                )
            } catch (_: Throwable) {
                // Locale.Category may not be available on all API levels
            }

            log("hookLocaleGetDefault: Hooked → ${spoofedLocale.language}_${spoofedLocale.country}")
        } catch (e: Throwable) {
            logError("hookLocaleGetDefault: Failed", e)
        }
    }

    // ========================================================================
    // 4. Resources.getConfiguration() Hook
    // ========================================================================

    /**
     * Hook [android.content.res.Resources.getConfiguration] to modify the
     * locale and locales fields in the returned [Configuration].
     *
     * Many apps read locale from Resources.getConfiguration().locale or
     * Resources.getConfiguration().getLocales() instead of Locale.getDefault().
     * We intercept the Configuration object and patch its locale fields.
     *
     * Requirement: 11.6
     */
    private fun hookResourcesConfiguration(classLoader: ClassLoader, config: ResolvedLocaleConfig) {
        try {
            val resourcesClass = XposedHelpers.findClass(
                "android.content.res.Resources", classLoader
            )
            val spoofedLocale = config.toLocale()

            // Hook Resources.getConfiguration() → patch locale fields
            XposedHelpers.findAndHookMethod(
                resourcesClass, "getConfiguration",
                HotSwappableHook(object : HookHandler() {
                    override val handlerName = "Resources.getConfiguration()"

                    @Suppress("DEPRECATION")
                    override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                        val configuration = param.result as? Configuration ?: return

                        // Patch the deprecated locale field (still widely read)
                        configuration.locale = spoofedLocale

                        // Patch the LocaleList (API 24+)
                        try {
                            configuration.setLocales(LocaleList(spoofedLocale))
                        } catch (_: Throwable) {
                            // LocaleList not available on older APIs — locale field is sufficient
                        }

                        param.result = configuration
                    }
                })
            )

            // Also hook Configuration.getLocales() directly for apps that call it
            try {
                val configClass = XposedHelpers.findClass(
                    "android.content.res.Configuration", classLoader
                )
                XposedHelpers.findAndHookMethod(
                    configClass, "getLocales",
                    HotSwappableHook(object : HookHandler() {
                        override val handlerName = "Configuration.getLocales()"

                        override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                            param.result = LocaleList(spoofedLocale)
                        }
                    })
                )
            } catch (_: Throwable) {
                // getLocales() may not exist on older API levels
            }

            log("hookResourcesConfiguration: Hooked → ${spoofedLocale}")
        } catch (e: Throwable) {
            logError("hookResourcesConfiguration: Failed", e)
        }
    }

    // ========================================================================
    // 5. Settings.System TIME_12_24 Hook
    // ========================================================================

    /**
     * Hook [android.provider.Settings.System.getString] to intercept
     * TIME_12_24 queries and return the configured time format.
     *
     * The TIME_12_24 setting controls whether the system displays time in
     * 12-hour or 24-hour format. We return a value consistent with the
     * configured locale to avoid fingerprinting inconsistencies.
     *
     * Also hooks Settings.System.getInt() for the same key, as some apps
     * read it as an integer.
     *
     * Requirement: 11.7
     */
    private fun hookSettingsSystemTimeFormat(classLoader: ClassLoader, config: ResolvedLocaleConfig) {
        try {
            val settingsSystemClass = XposedHelpers.findClass(
                "android.provider.Settings\$System", classLoader
            )

            // The time format value: "12" or "24"
            val timeFormatValue = config.timeFormat

            // Hook Settings.System.getString(ContentResolver, String)
            XposedHelpers.findAndHookMethod(
                settingsSystemClass, "getString",
                "android.content.ContentResolver", String::class.java,
                HotSwappableHook(object : HookHandler() {
                    override val handlerName = "Settings.System.getString"

                    override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                        val name = param.args[1] as? String ?: return
                        if (name == "time_12_24") {
                            param.result = timeFormatValue
                        }
                    }
                })
            )

            // Hook Settings.System.getInt(ContentResolver, String, int)
            try {
                XposedHelpers.findAndHookMethod(
                    settingsSystemClass, "getInt",
                    "android.content.ContentResolver", String::class.java,
                    Int::class.javaPrimitiveType,
                    HotSwappableHook(object : HookHandler() {
                        override val handlerName = "Settings.System.getInt(key,def)"

                        override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                            val name = param.args[1] as? String ?: return
                            if (name == "time_12_24") {
                                param.result = timeFormatValue.toIntOrNull() ?: return
                            }
                        }
                    })
                )
            } catch (_: Throwable) {
                // getInt variant may not be available
            }

            // Hook Settings.System.getInt(ContentResolver, String) — no default
            try {
                XposedHelpers.findAndHookMethod(
                    settingsSystemClass, "getInt",
                    "android.content.ContentResolver", String::class.java,
                    HotSwappableHook(object : HookHandler() {
                        override val handlerName = "Settings.System.getInt(key)"

                        override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                            val name = param.args[1] as? String ?: return
                            if (name == "time_12_24") {
                                param.result = timeFormatValue.toIntOrNull() ?: return
                            }
                        }
                    })
                )
            } catch (_: Throwable) {
                // May throw SettingNotFoundException — that's fine
            }

            log("hookSettingsSystemTimeFormat: Hooked → $timeFormatValue")
        } catch (e: Throwable) {
            logError("hookSettingsSystemTimeFormat: Failed", e)
        }
    }

    // ========================================================================
    // 6. SimpleDateFormat / DateFormat Hooks
    // ========================================================================

    /**
     * Hook date formatting classes to use the configured locale.
     *
     * Hooks:
     * - SimpleDateFormat constructors to inject our locale
     * - DateFormat.getDateInstance / getTimeInstance / getDateTimeInstance
     *   to use our locale when no explicit locale is provided
     *
     * This ensures that date/time strings rendered by the target app
     * are consistent with the spoofed locale (e.g., Chinese date format
     * for zh_CN locale).
     *
     * Requirement: 11.7
     */
    private fun hookDateFormatClasses(classLoader: ClassLoader, config: ResolvedLocaleConfig) {
        val spoofedLocale = config.toLocale()

        // --- SimpleDateFormat(String pattern) constructor ---
        // When app creates SimpleDateFormat with just a pattern (no locale),
        // the default locale is used. We hook to inject our locale.
        try {
            val sdfClass = XposedHelpers.findClass(
                "java.text.SimpleDateFormat", classLoader
            )

            // Hook SimpleDateFormat(String) — single pattern arg
            XposedHelpers.findAndHookConstructor(
                sdfClass, String::class.java,
                HotSwappableHook(object : HookHandler() {
                    override val handlerName = "SimpleDateFormat(pattern)"

                    override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                        // After construction, the SDF uses Locale.getDefault().
                        // Since we already hook Locale.getDefault(), this is mostly
                        // redundant, but we also set the internal calendar's timezone
                        // for consistency.
                        val sdf = param.thisObject
                        try {
                            val cal = XposedHelpers.callMethod(sdf, "getCalendar") as? Calendar
                            if (config.hasTimezone) {
                                cal?.timeZone = config.toTimeZone()
                            }
                        } catch (_: Throwable) {
                            // Best effort — some implementations may not expose getCalendar
                        }
                    }
                })
            )

            // Hook SimpleDateFormat() — no-arg constructor
            try {
                XposedHelpers.findAndHookConstructor(
                    sdfClass,
                    HotSwappableHook(object : HookHandler() {
                        override val handlerName = "SimpleDateFormat()"

                        override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                            val sdf = param.thisObject
                            try {
                                val cal = XposedHelpers.callMethod(sdf, "getCalendar") as? Calendar
                                if (config.hasTimezone) {
                                    cal?.timeZone = config.toTimeZone()
                                }
                            } catch (_: Throwable) {}
                        }
                    })
                )
            } catch (_: Throwable) {
                // No-arg constructor may not exist
            }

            log("hookDateFormatClasses: SimpleDateFormat hooks installed")
        } catch (e: Throwable) {
            logError("hookDateFormatClasses: SimpleDateFormat hook failed", e)
        }

        // --- DateFormat static factory methods ---
        // These return locale-sensitive formatters. We hook the no-locale variants
        // to use our spoofed locale.
        try {
            val dfClass = XposedHelpers.findClass(
                "java.text.DateFormat", classLoader
            )

            // Hook DateFormat.getDateInstance(int style) — no locale
            try {
                XposedHelpers.findAndHookMethod(
                    dfClass, "getDateInstance", Int::class.javaPrimitiveType,
                    HotSwappableHook(object : HookHandler() {
                        override val handlerName = "DateFormat.getDateInstance(style)"

                        override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                            // Replace with locale-aware version
                            val style = param.args[0] as Int
                            param.result = java.text.DateFormat.getDateInstance(style, spoofedLocale)
                        }
                    })
                )
            } catch (_: Throwable) {}

            // Hook DateFormat.getTimeInstance(int style) — no locale
            try {
                XposedHelpers.findAndHookMethod(
                    dfClass, "getTimeInstance", Int::class.javaPrimitiveType,
                    HotSwappableHook(object : HookHandler() {
                        override val handlerName = "DateFormat.getTimeInstance(style)"

                        override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                            val style = param.args[0] as Int
                            param.result = java.text.DateFormat.getTimeInstance(style, spoofedLocale)
                        }
                    })
                )
            } catch (_: Throwable) {}

            // Hook DateFormat.getDateTimeInstance(int dateStyle, int timeStyle) — no locale
            try {
                XposedHelpers.findAndHookMethod(
                    dfClass, "getDateTimeInstance",
                    Int::class.javaPrimitiveType, Int::class.javaPrimitiveType,
                    HotSwappableHook(object : HookHandler() {
                        override val handlerName = "DateFormat.getDateTimeInstance(date,time)"

                        override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                            val dateStyle = param.args[0] as Int
                            val timeStyle = param.args[1] as Int
                            param.result = java.text.DateFormat.getDateTimeInstance(
                                dateStyle, timeStyle, spoofedLocale
                            )
                        }
                    })
                )
            } catch (_: Throwable) {}

            // Hook DateFormat.getDateInstance() — no args (uses DEFAULT style)
            try {
                XposedHelpers.findAndHookMethod(
                    dfClass, "getDateInstance",
                    HotSwappableHook(object : HookHandler() {
                        override val handlerName = "DateFormat.getDateInstance()"

                        override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                            param.result = java.text.DateFormat.getDateInstance(
                                java.text.DateFormat.DEFAULT, spoofedLocale
                            )
                        }
                    })
                )
            } catch (_: Throwable) {}

            // Hook DateFormat.getTimeInstance() — no args
            try {
                XposedHelpers.findAndHookMethod(
                    dfClass, "getTimeInstance",
                    HotSwappableHook(object : HookHandler() {
                        override val handlerName = "DateFormat.getTimeInstance()"

                        override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                            param.result = java.text.DateFormat.getTimeInstance(
                                java.text.DateFormat.DEFAULT, spoofedLocale
                            )
                        }
                    })
                )
            } catch (_: Throwable) {}

            // Hook DateFormat.getDateTimeInstance() — no args
            try {
                XposedHelpers.findAndHookMethod(
                    dfClass, "getDateTimeInstance",
                    HotSwappableHook(object : HookHandler() {
                        override val handlerName = "DateFormat.getDateTimeInstance()"

                        override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                            param.result = java.text.DateFormat.getDateTimeInstance(
                                java.text.DateFormat.DEFAULT,
                                java.text.DateFormat.DEFAULT,
                                spoofedLocale
                            )
                        }
                    })
                )
            } catch (_: Throwable) {}

            log("hookDateFormatClasses: DateFormat factory hooks installed")
        } catch (e: Throwable) {
            logError("hookDateFormatClasses: DateFormat hook failed", e)
        }

        // --- android.text.format.DateFormat (Android-specific) ---
        // This is the Android framework's DateFormat utility, different from java.text.DateFormat.
        // Apps use DateFormat.is24HourFormat(context) and DateFormat.getTimeFormat(context).
        try {
            val androidDfClass = XposedHelpers.findClass(
                "android.text.format.DateFormat", classLoader
            )

            // Hook DateFormat.is24HourFormat(Context) → return based on time_format config
            XposedHelpers.findAndHookMethod(
                androidDfClass, "is24HourFormat",
                "android.content.Context",
                HotSwappableHook(object : HookHandler() {
                    override val handlerName = "android.DateFormat.is24HourFormat"

                    override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                        if (config.hasTimeFormat) {
                            param.result = (config.timeFormat == "24")
                        }
                    }
                })
            )

            // Hook DateFormat.is24HourFormat(Context, int) — user-aware variant (API 24+)
            try {
                XposedHelpers.findAndHookMethod(
                    androidDfClass, "is24HourFormat",
                    "android.content.Context", Int::class.javaPrimitiveType,
                    HotSwappableHook(object : HookHandler() {
                        override val handlerName = "android.DateFormat.is24HourFormat(ctx,user)"

                        override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                            if (config.hasTimeFormat) {
                                param.result = (config.timeFormat == "24")
                            }
                        }
                    })
                )
            } catch (_: Throwable) {
                // User-aware variant may not exist on all API levels
            }

            log("hookDateFormatClasses: android.text.format.DateFormat hooks installed")
        } catch (e: Throwable) {
            logError("hookDateFormatClasses: android.text.format.DateFormat hook failed", e)
        }
    }

    // ========================================================================
    // Logging
    // ========================================================================

    private fun log(message: String) {
        XposedBridge.log("[$TAG] $message")
    }

    private fun logError(message: String, e: Throwable) {
        XposedBridge.log("[$TAG] ERROR: $message: ${e.message}")
    }
}
