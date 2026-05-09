package com.tiger.xposed.hooks

import android.annotation.SuppressLint
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import de.robv.android.xposed.callbacks.XC_LoadPackage
import com.tiger.xposed.bridge.ConfigBridge
import com.tiger.xposed.bridge.ConfigBridge.SimMaskConfig
import com.tiger.xposed.bridge.ConfigBridge.FiveGMaskConfig
import com.tiger.xposed.util.HookHandler
import com.tiger.xposed.util.HotSwappableHook

/**
 * SIM card, carrier, eSIM, and 5G NR spoofing hooks.
 *
 * This hook module covers ALL SIM/carrier/network identity surfaces:
 *
 * 1. **TelephonyManager** — getSimOperator, getSimOperatorName, getSimCountryIso,
 *    getSimSerialNumber, getSubscriberId, getLine1Number, getNetworkOperator,
 *    getNetworkOperatorName, getNetworkCountryIso, getNetworkType, getDataNetworkType,
 *    getVoiceNetworkType, getPhoneType, getSimState, getGroupIdLevel1
 * 2. **SubscriptionManager** — getActiveSubscriptionInfoList, getActiveSubscriptionInfo,
 *    getAccessibleSubscriptionInfoList
 * 3. **Dual-SIM** — Independent values per slot (slot 0 and slot 1)
 * 4. **Signal & Cell** — getSignalStrength, getAllCellInfo for 5G NR / LTE / GSM
 * 5. **EuiccManager** — getEid for eSIM spoofing
 * 6. **5G NR** — NR Band, SSB Index, gNB ID, RSRP-SS, RSRQ-SS, SINR-SS
 * 7. **TelephonyRegistry** — notifySignalStrengthForPhoneId, notifyServiceStateForPhoneId
 *
 * All spoofed values come from the active Profile via [ConfigBridge.ConfigPayload].
 *
 * Requirements: 4.1, 4.2, 4.3, 4.4, 4.5, 4.6, 4.7, 4.8
 */
@SuppressLint("PrivateApi", "DiscouragedPrivateApi")
object SimMaskHook {

    private const val TAG = "Tiger.SimMask"

    /**
     * Install all SIM/carrier/5G hooks for the target package.
     */
    fun install(lpparam: XC_LoadPackage.LoadPackageParam, config: ConfigBridge.ConfigPayload) {
        val simConfigs = config.sim
        val fiveGConfig = config.fiveG

        if (simConfigs.isEmpty()) {
            log("install: No SIM config for ${lpparam.packageName}, skipping")
            return
        }

        val slotConfigMap = simConfigs.associateBy { it.slot }
        val primarySim = slotConfigMap[0] ?: simConfigs.first()

        hookTelephonyManagerSimInfo(lpparam.classLoader, slotConfigMap, primarySim)
        hookSubscriptionManager(lpparam.classLoader, simConfigs)
        hookSignalAndCellInfo(lpparam.classLoader, primarySim, fiveGConfig)
        hookEuiccManager(lpparam.classLoader, primarySim)
        if (fiveGConfig != null) {
            hook5gNrParameters(lpparam.classLoader, fiveGConfig)
        }
        hookTelephonyRegistry(lpparam.classLoader, primarySim, fiveGConfig)

        log("install: All SIM/carrier/5G hooks installed for ${lpparam.packageName}")
    }


    // ========================================================================
    // 1. TelephonyManager SIM/Carrier Info Hooks (Requirement 4.1, 4.3)
    // ========================================================================

    private fun hookTelephonyManagerSimInfo(
        classLoader: ClassLoader,
        slotConfigMap: Map<Int, SimMaskConfig>,
        primarySim: SimMaskConfig
    ) {
        try {
            val tmClass = XposedHelpers.findClass(
                "android.telephony.TelephonyManager", classLoader
            )

            hookTmMethod(tmClass, "getSimOperator", slotConfigMap, primarySim) { it.operatorCode }
            hookTmMethod(tmClass, "getSimOperatorName", slotConfigMap, primarySim) { it.operatorName }
            hookTmMethod(tmClass, "getSimCountryIso", slotConfigMap, primarySim) { it.countryIso }
            hookTmMethod(tmClass, "getSimSerialNumber", slotConfigMap, primarySim) { it.simSerial }
            hookTmMethod(tmClass, "getSubscriberId", slotConfigMap, primarySim) { it.subscriberId }
            hookTmMethod(tmClass, "getLine1Number", slotConfigMap, primarySim) { it.line1Number }
            hookTmMethod(tmClass, "getNetworkOperator", slotConfigMap, primarySim) { it.operatorCode }
            hookTmMethod(tmClass, "getNetworkOperatorName", slotConfigMap, primarySim) { it.operatorName }
            hookTmMethod(tmClass, "getNetworkCountryIso", slotConfigMap, primarySim) { it.countryIso }
            hookTmMethod(tmClass, "getGroupIdLevel1", slotConfigMap, primarySim) { it.groupIdLevel1 }

            hookTmMethodInt(tmClass, "getNetworkType", slotConfigMap, primarySim) { it.networkType }
            hookTmMethodInt(tmClass, "getDataNetworkType", slotConfigMap, primarySim) { it.dataNetworkType }
            hookTmMethodInt(tmClass, "getVoiceNetworkType", slotConfigMap, primarySim) { it.voiceNetworkType }
            hookTmMethodInt(tmClass, "getPhoneType", slotConfigMap, primarySim) { it.phoneType }
            hookTmMethodInt(tmClass, "getSimState", slotConfigMap, primarySim) { it.simState }

            log("hookTelephonyManagerSimInfo: All TelephonyManager SIM hooks installed")
        } catch (e: Throwable) {
            logError("hookTelephonyManagerSimInfo: Failed", e)
        }
    }

    /**
     * Hook a TelephonyManager method returning String.
     * Hooks both no-arg and int-slot variants.
     */
    private fun hookTmMethod(
        tmClass: Class<*>,
        methodName: String,
        slotConfigMap: Map<Int, SimMaskConfig>,
        primarySim: SimMaskConfig,
        valueExtractor: (SimMaskConfig) -> String
    ) {
        val primaryValue = valueExtractor(primarySim)
        if (primaryValue.isEmpty()) return

        try {
            XposedHelpers.findAndHookMethod(
                tmClass, methodName,
                HotSwappableHook(object : HookHandler() {
                    override val handlerName = "TM.$methodName()"
                    override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                        val slot = resolveSlotFromTm(param.thisObject)
                        val config = slotConfigMap[slot] ?: primarySim
                        val value = valueExtractor(config)
                        if (value.isNotEmpty()) param.result = value
                    }
                })
            )
        } catch (_: Throwable) {}

        try {
            XposedHelpers.findAndHookMethod(
                tmClass, methodName, Int::class.javaPrimitiveType,
                HotSwappableHook(object : HookHandler() {
                    override val handlerName = "TM.$methodName(slot)"
                    override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                        val slot = normalizeSlot((param.args[0] as? Int) ?: 0)
                        val config = slotConfigMap[slot] ?: primarySim
                        val value = valueExtractor(config)
                        if (value.isNotEmpty()) param.result = value
                    }
                })
            )
        } catch (_: Throwable) {}
    }

    /**
     * Hook a TelephonyManager method returning Int.
     */
    private fun hookTmMethodInt(
        tmClass: Class<*>,
        methodName: String,
        slotConfigMap: Map<Int, SimMaskConfig>,
        primarySim: SimMaskConfig,
        valueExtractor: (SimMaskConfig) -> Int
    ) {
        try {
            XposedHelpers.findAndHookMethod(
                tmClass, methodName,
                HotSwappableHook(object : HookHandler() {
                    override val handlerName = "TM.$methodName()"
                    override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                        val slot = resolveSlotFromTm(param.thisObject)
                        val config = slotConfigMap[slot] ?: primarySim
                        param.result = valueExtractor(config)
                    }
                })
            )
        } catch (_: Throwable) {}

        try {
            XposedHelpers.findAndHookMethod(
                tmClass, methodName, Int::class.javaPrimitiveType,
                HotSwappableHook(object : HookHandler() {
                    override val handlerName = "TM.$methodName(slot)"
                    override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                        val slot = normalizeSlot((param.args[0] as? Int) ?: 0)
                        val config = slotConfigMap[slot] ?: primarySim
                        param.result = valueExtractor(config)
                    }
                })
            )
        } catch (_: Throwable) {}
    }


    // ========================================================================
    // 2. SubscriptionManager Hooks (Requirement 4.2)
    // ========================================================================

    private fun hookSubscriptionManager(
        classLoader: ClassLoader,
        simConfigs: List<SimMaskConfig>
    ) {
        try {
            val smClass = XposedHelpers.findClass(
                "android.telephony.SubscriptionManager", classLoader
            )
            val subInfoClass = XposedHelpers.findClass(
                "android.telephony.SubscriptionInfo", classLoader
            )

            // getActiveSubscriptionInfoList()
            try {
                XposedHelpers.findAndHookMethod(
                    smClass, "getActiveSubscriptionInfoList",
                    HotSwappableHook(object : HookHandler() {
                        override val handlerName = "SM.getActiveSubscriptionInfoList"
                        override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                            val spoofed = buildSubscriptionInfoList(subInfoClass, simConfigs)
                            if (spoofed.isNotEmpty()) param.result = spoofed
                        }
                    })
                )
            } catch (_: Throwable) {}

            // getAccessibleSubscriptionInfoList()
            try {
                XposedHelpers.findAndHookMethod(
                    smClass, "getAccessibleSubscriptionInfoList",
                    HotSwappableHook(object : HookHandler() {
                        override val handlerName = "SM.getAccessibleSubscriptionInfoList"
                        override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                            val spoofed = buildSubscriptionInfoList(subInfoClass, simConfigs)
                            if (spoofed.isNotEmpty()) param.result = spoofed
                        }
                    })
                )
            } catch (_: Throwable) {}

            // getActiveSubscriptionInfo(int subId)
            try {
                XposedHelpers.findAndHookMethod(
                    smClass, "getActiveSubscriptionInfo", Int::class.javaPrimitiveType,
                    HotSwappableHook(object : HookHandler() {
                        override val handlerName = "SM.getActiveSubscriptionInfo"
                        override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                            val subId = (param.args[0] as? Int) ?: 0
                            val slot = normalizeSlot(subId)
                            val simConfig = simConfigs.find { it.slot == slot }
                                ?: simConfigs.firstOrNull() ?: return
                            val spoofed = buildSubscriptionInfo(subInfoClass, simConfig)
                            if (spoofed != null) param.result = spoofed
                        }
                    })
                )
            } catch (_: Throwable) {}

            // getActiveSubscriptionInfoForSimSlotIndex(int slotIndex)
            try {
                XposedHelpers.findAndHookMethod(
                    smClass, "getActiveSubscriptionInfoForSimSlotIndex",
                    Int::class.javaPrimitiveType,
                    HotSwappableHook(object : HookHandler() {
                        override val handlerName = "SM.getActiveSubscriptionInfoForSimSlotIndex"
                        override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                            val slot = (param.args[0] as? Int) ?: 0
                            val simConfig = simConfigs.find { it.slot == slot }
                                ?: simConfigs.firstOrNull() ?: return
                            val spoofed = buildSubscriptionInfo(subInfoClass, simConfig)
                            if (spoofed != null) param.result = spoofed
                        }
                    })
                )
            } catch (_: Throwable) {}

            // getActiveSubscriptionInfoCount()
            try {
                XposedHelpers.findAndHookMethod(
                    smClass, "getActiveSubscriptionInfoCount",
                    HotSwappableHook(object : HookHandler() {
                        override val handlerName = "SM.getActiveSubscriptionInfoCount"
                        override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                            param.result = simConfigs.size
                        }
                    })
                )
            } catch (_: Throwable) {}

            log("hookSubscriptionManager: SubscriptionManager hooks installed")
        } catch (e: Throwable) {
            logError("hookSubscriptionManager: Failed", e)
        }
    }

    private fun buildSubscriptionInfoList(
        subInfoClass: Class<*>,
        simConfigs: List<SimMaskConfig>
    ): List<Any> {
        return simConfigs.mapNotNull { buildSubscriptionInfo(subInfoClass, it) }
    }

    private fun buildSubscriptionInfo(subInfoClass: Class<*>, config: SimMaskConfig): Any? {
        return try {
            // Try Builder (API 33+)
            val builderClass = try {
                Class.forName("android.telephony.SubscriptionInfo\$Builder")
            } catch (_: ClassNotFoundException) { null }

            if (builderClass != null) {
                buildSubInfoViaBuilder(builderClass, config)
            } else {
                buildSubInfoViaReflection(subInfoClass, config)
            }
        } catch (e: Throwable) {
            logError("buildSubscriptionInfo: Failed for slot ${config.slot}", e)
            null
        }
    }

    private fun buildSubInfoViaBuilder(builderClass: Class<*>, config: SimMaskConfig): Any? {
        return try {
            val builder = builderClass.getDeclaredConstructor().newInstance()
            trySetBuilderInt(builder, "setId", config.slot)
            trySetBuilderInt(builder, "setSimSlotIndex", config.slot)
            if (config.operatorName.isNotEmpty()) {
                trySetBuilderStr(builder, "setCarrierName", config.operatorName)
                trySetBuilderStr(builder, "setDisplayName", config.operatorName)
            }
            if (config.operatorCode.length >= 5) {
                trySetBuilderStr(builder, "setMcc", config.operatorCode.substring(0, 3))
                trySetBuilderStr(builder, "setMnc", config.operatorCode.substring(3))
            }
            if (config.simSerial.isNotEmpty()) {
                trySetBuilderStr(builder, "setIccId", config.simSerial)
            }
            if (config.countryIso.isNotEmpty()) {
                trySetBuilderStr(builder, "setCountryIso", config.countryIso)
            }
            if (config.line1Number.isNotEmpty()) {
                trySetBuilderStr(builder, "setNumber", config.line1Number)
            }
            builderClass.getMethod("build").invoke(builder)
        } catch (e: Throwable) {
            logError("buildSubInfoViaBuilder: Failed", e)
            null
        }
    }

    private fun buildSubInfoViaReflection(subInfoClass: Class<*>, config: SimMaskConfig): Any? {
        return try {
            val constructor = subInfoClass.declaredConstructors
                .maxByOrNull { it.parameterCount } ?: return null
            constructor.isAccessible = true

            val args = constructor.parameterTypes.map { type ->
                when {
                    type == Int::class.javaPrimitiveType -> 0
                    type == Long::class.javaPrimitiveType -> 0L
                    type == Boolean::class.javaPrimitiveType -> false
                    type == String::class.java -> ""
                    type == CharSequence::class.java -> "" as CharSequence
                    type.isArray -> java.lang.reflect.Array.newInstance(type.componentType!!, 0)
                    else -> null
                }
            }.toTypedArray()

            val instance = constructor.newInstance(*args)
            setFieldSafe(instance, "mId", config.slot)
            setFieldSafe(instance, "mSimSlotIndex", config.slot)
            if (config.operatorName.isNotEmpty()) {
                setFieldSafe(instance, "mCarrierName", config.operatorName)
                setFieldSafe(instance, "mDisplayName", config.operatorName)
            }
            if (config.simSerial.isNotEmpty()) {
                setFieldSafe(instance, "mIccId", config.simSerial)
            }
            if (config.countryIso.isNotEmpty()) {
                setFieldSafe(instance, "mCountryIso", config.countryIso)
            }
            if (config.line1Number.isNotEmpty()) {
                setFieldSafe(instance, "mNumber", config.line1Number)
            }
            if (config.operatorCode.length >= 5) {
                setFieldSafe(instance, "mMcc", config.operatorCode.substring(0, 3).toIntOrNull() ?: 0)
                setFieldSafe(instance, "mMnc", config.operatorCode.substring(3).toIntOrNull() ?: 0)
                setFieldSafe(instance, "mMccString", config.operatorCode.substring(0, 3))
                setFieldSafe(instance, "mMncString", config.operatorCode.substring(3))
            }
            instance
        } catch (e: Throwable) {
            logError("buildSubInfoViaReflection: Failed", e)
            null
        }
    }


    // ========================================================================
    // 3. Signal Strength & Cell Info Hooks (Requirement 4.4)
    // ========================================================================

    private fun hookSignalAndCellInfo(
        classLoader: ClassLoader,
        primarySim: SimMaskConfig,
        fiveGConfig: FiveGMaskConfig?
    ) {
        try {
            val tmClass = XposedHelpers.findClass(
                "android.telephony.TelephonyManager", classLoader
            )

            // getSignalStrength()
            try {
                XposedHelpers.findAndHookMethod(
                    tmClass, "getSignalStrength",
                    HotSwappableHook(object : HookHandler() {
                        override val handlerName = "TM.getSignalStrength"
                        override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                            val original = param.result ?: return
                            spoofSignalStrength(classLoader, original, primarySim, fiveGConfig)
                            // We modify in-place, result is already the same object
                        }
                    })
                )
            } catch (_: Throwable) {}

            // getAllCellInfo()
            try {
                XposedHelpers.findAndHookMethod(
                    tmClass, "getAllCellInfo",
                    HotSwappableHook(object : HookHandler() {
                        override val handlerName = "TM.getAllCellInfo"
                        override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                            val spoofed = buildSpoofedCellInfoList(classLoader, primarySim, fiveGConfig)
                            if (spoofed.isNotEmpty()) param.result = spoofed
                        }
                    })
                )
            } catch (_: Throwable) {}

            log("hookSignalAndCellInfo: Signal/Cell hooks installed")
        } catch (e: Throwable) {
            logError("hookSignalAndCellInfo: Failed", e)
        }
    }

    private fun spoofSignalStrength(
        classLoader: ClassLoader,
        signalStrength: Any,
        simConfig: SimMaskConfig,
        fiveGConfig: FiveGMaskConfig?
    ) {
        try {
            if (fiveGConfig != null && isNrNetworkType(simConfig.networkType)) {
                try {
                    val nrClass = XposedHelpers.findClass(
                        "android.telephony.CellSignalStrengthNr", classLoader
                    )
                    val getCss = signalStrength.javaClass.getMethod(
                        "getCellSignalStrengths", Class::class.java
                    )
                    @Suppress("UNCHECKED_CAST")
                    val nrList = getCss.invoke(signalStrength, nrClass) as? List<Any>
                    if (!nrList.isNullOrEmpty()) {
                        val nrSs = nrList.first()
                        setFieldSafe(nrSs, "mSsRsrp", fiveGConfig.rsrpSs)
                        setFieldSafe(nrSs, "mSsRsrq", fiveGConfig.rsrqSs)
                        setFieldSafe(nrSs, "mSsSinr", fiveGConfig.sinrSs)
                    }
                } catch (_: Throwable) {}
            }
            setFieldSafe(signalStrength, "mLevel", 3)
        } catch (_: Throwable) {}
    }

    private fun buildSpoofedCellInfoList(
        classLoader: ClassLoader,
        simConfig: SimMaskConfig,
        fiveGConfig: FiveGMaskConfig?
    ): List<Any> {
        val result = mutableListOf<Any>()
        val mcc = if (simConfig.operatorCode.length >= 3) simConfig.operatorCode.substring(0, 3) else "460"
        val mnc = if (simConfig.operatorCode.length >= 5) simConfig.operatorCode.substring(3) else "00"

        if (fiveGConfig != null && isNrNetworkType(simConfig.networkType)) {
            buildCellInfoNr(classLoader, mcc, mnc, fiveGConfig)?.let { result.add(it) }
        }
        buildCellInfoLte(classLoader, mcc, mnc)?.let { result.add(it) }
        return result
    }

    private fun buildCellInfoNr(
        classLoader: ClassLoader, mcc: String, mnc: String, fiveGConfig: FiveGMaskConfig
    ): Any? {
        return try {
            val ciNrClass = XposedHelpers.findClass("android.telephony.CellIdentityNr", classLoader)
            val cssNrClass = XposedHelpers.findClass("android.telephony.CellSignalStrengthNr", classLoader)
            val cellInfoNrClass = XposedHelpers.findClass("android.telephony.CellInfoNr", classLoader)

            val cellIdentity = createInstanceSafe(ciNrClass)
            if (cellIdentity != null) {
                setFieldSafe(cellIdentity, "mMccStr", mcc)
                setFieldSafe(cellIdentity, "mMncStr", mnc)
                setFieldSafe(cellIdentity, "mNrArfcn", fiveGConfig.nrBand)
                setFieldSafe(cellIdentity, "mPci", fiveGConfig.ssbIndex)
                setFieldSafe(cellIdentity, "mNci", fiveGConfig.gnbId)
            }

            val signalStrength = createInstanceSafe(cssNrClass)
            if (signalStrength != null) {
                setFieldSafe(signalStrength, "mSsRsrp", fiveGConfig.rsrpSs)
                setFieldSafe(signalStrength, "mSsRsrq", fiveGConfig.rsrqSs)
                setFieldSafe(signalStrength, "mSsSinr", fiveGConfig.sinrSs)
                val level = when {
                    fiveGConfig.rsrpSs >= -80 -> 4
                    fiveGConfig.rsrpSs >= -90 -> 3
                    fiveGConfig.rsrpSs >= -100 -> 2
                    fiveGConfig.rsrpSs >= -110 -> 1
                    else -> 0
                }
                setFieldSafe(signalStrength, "mLevel", level)
            }

            if (cellIdentity != null && signalStrength != null) {
                val cellInfo = createInstanceSafe(cellInfoNrClass)
                if (cellInfo != null) {
                    setFieldSafe(cellInfo, "mCellIdentity", cellIdentity)
                    setFieldSafe(cellInfo, "mCellSignalStrength", signalStrength)
                    setFieldSafe(cellInfo, "mRegistered", true)
                    setFieldSafe(cellInfo, "mTimeStamp", System.nanoTime())
                }
                cellInfo
            } else null
        } catch (e: Throwable) {
            logError("buildCellInfoNr: Failed", e)
            null
        }
    }

    private fun buildCellInfoLte(classLoader: ClassLoader, mcc: String, mnc: String): Any? {
        return try {
            val ciLteClass = XposedHelpers.findClass("android.telephony.CellIdentityLte", classLoader)
            val cssLteClass = XposedHelpers.findClass("android.telephony.CellSignalStrengthLte", classLoader)
            val cellInfoLteClass = XposedHelpers.findClass("android.telephony.CellInfoLte", classLoader)

            val cellIdentity = createInstanceSafe(ciLteClass)
            if (cellIdentity != null) {
                setFieldSafe(cellIdentity, "mMccStr", mcc)
                setFieldSafe(cellIdentity, "mMncStr", mnc)
                setFieldSafe(cellIdentity, "mCi", 12345678)
                setFieldSafe(cellIdentity, "mTac", 1234)
                setFieldSafe(cellIdentity, "mEarfcn", 1300)
                setFieldSafe(cellIdentity, "mPci", 100)
            }

            val signalStrength = createInstanceSafe(cssLteClass)
            if (signalStrength != null) {
                setFieldSafe(signalStrength, "mRsrp", -85)
                setFieldSafe(signalStrength, "mRsrq", -8)
                setFieldSafe(signalStrength, "mRssnr", 15)
                setFieldSafe(signalStrength, "mSignalStrength", 20)
                setFieldSafe(signalStrength, "mLevel", 3)
            }

            if (cellIdentity != null && signalStrength != null) {
                val cellInfo = createInstanceSafe(cellInfoLteClass)
                if (cellInfo != null) {
                    setFieldSafe(cellInfo, "mCellIdentity", cellIdentity)
                    setFieldSafe(cellInfo, "mCellSignalStrength", signalStrength)
                    setFieldSafe(cellInfo, "mRegistered", true)
                    setFieldSafe(cellInfo, "mTimeStamp", System.nanoTime())
                }
                cellInfo
            } else null
        } catch (e: Throwable) {
            logError("buildCellInfoLte: Failed", e)
            null
        }
    }


    // ========================================================================
    // 4. EuiccManager Hooks (Requirement 4.6)
    // ========================================================================

    private fun hookEuiccManager(classLoader: ClassLoader, primarySim: SimMaskConfig) {
        if (primarySim.eid.isEmpty()) return

        try {
            val euiccClass = XposedHelpers.findClass(
                "android.telephony.euicc.EuiccManager", classLoader
            )

            try {
                XposedHelpers.findAndHookMethod(
                    euiccClass, "getEid",
                    HotSwappableHook(object : HookHandler() {
                        override val handlerName = "EuiccManager.getEid"
                        override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                            param.result = primarySim.eid
                        }
                    })
                )
            } catch (_: Throwable) {}

            try {
                XposedHelpers.findAndHookMethod(
                    euiccClass, "isEnabled",
                    HotSwappableHook(object : HookHandler() {
                        override val handlerName = "EuiccManager.isEnabled"
                        override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                            param.result = true
                        }
                    })
                )
            } catch (_: Throwable) {}

            log("hookEuiccManager: EuiccManager hooks installed")
        } catch (e: Throwable) {
            logError("hookEuiccManager: Failed", e)
        }
    }

    // ========================================================================
    // 5. 5G NR Specific Parameter Hooks (Requirement 4.7)
    // ========================================================================

    private fun hook5gNrParameters(classLoader: ClassLoader, fiveGConfig: FiveGMaskConfig) {
        try {
            // CellSignalStrengthNr getter hooks
            val cssNrClass = try {
                XposedHelpers.findClass("android.telephony.CellSignalStrengthNr", classLoader)
            } catch (_: Throwable) { null }

            if (cssNrClass != null) {
                hookMethodSafe(cssNrClass, "getSsRsrp") { it.result = fiveGConfig.rsrpSs }
                hookMethodSafe(cssNrClass, "getSsRsrq") { it.result = fiveGConfig.rsrqSs }
                hookMethodSafe(cssNrClass, "getSsSinr") { it.result = fiveGConfig.sinrSs }
                hookMethodSafe(cssNrClass, "getLevel") {
                    it.result = when {
                        fiveGConfig.rsrpSs >= -80 -> 4
                        fiveGConfig.rsrpSs >= -90 -> 3
                        fiveGConfig.rsrpSs >= -100 -> 2
                        fiveGConfig.rsrpSs >= -110 -> 1
                        else -> 0
                    }
                }
            }

            // CellIdentityNr getter hooks
            val ciNrClass = try {
                XposedHelpers.findClass("android.telephony.CellIdentityNr", classLoader)
            } catch (_: Throwable) { null }

            if (ciNrClass != null) {
                hookMethodSafe(ciNrClass, "getNrarfcn") { it.result = fiveGConfig.nrBand }
                hookMethodSafe(ciNrClass, "getPci") { it.result = fiveGConfig.ssbIndex }
                hookMethodSafe(ciNrClass, "getNci") { it.result = fiveGConfig.gnbId }
            }

            // ServiceState NR state hooks
            val ssClass = try {
                XposedHelpers.findClass("android.telephony.ServiceState", classLoader)
            } catch (_: Throwable) { null }

            if (ssClass != null) {
                hookMethodSafe(ssClass, "getNrState") { it.result = 3 } // NR_STATE_CONNECTED
                hookMethodSafe(ssClass, "getDataNetworkType") { it.result = 20 } // NETWORK_TYPE_NR
            }

            log("hook5gNrParameters: 5G NR hooks installed")
        } catch (e: Throwable) {
            logError("hook5gNrParameters: Failed", e)
        }
    }

    // ========================================================================
    // 6. TelephonyRegistry Hooks (Requirement 4.8)
    // ========================================================================

    private fun hookTelephonyRegistry(
        classLoader: ClassLoader,
        primarySim: SimMaskConfig,
        fiveGConfig: FiveGMaskConfig?
    ) {
        try {
            val registryClass = try {
                XposedHelpers.findClass("com.android.server.TelephonyRegistry", classLoader)
            } catch (_: Throwable) {
                try {
                    XposedHelpers.findClass(
                        "com.android.internal.telephony.ITelephonyRegistry\$Stub", classLoader
                    )
                } catch (_: Throwable) { null }
            }

            if (registryClass == null) {
                log("hookTelephonyRegistry: Class not found (expected in non-system processes)")
                return
            }

            // notifySignalStrengthForPhoneId / notifySignalStrength
            try {
                val methods = registryClass.declaredMethods.filter {
                    it.name == "notifySignalStrengthForPhoneId" ||
                    it.name == "notifySignalStrength"
                }
                for (method in methods) {
                    XposedBridge.hookMethod(method, HotSwappableHook(object : HookHandler() {
                        override val handlerName = "TelRegistry.${method.name}"
                        override fun beforeHookedMethod(param: XC_MethodHook.MethodHookParam) {
                            for (i in param.args.indices) {
                                val arg = param.args[i] ?: continue
                                if (arg.javaClass.name == "android.telephony.SignalStrength") {
                                    spoofSignalStrength(classLoader, arg, primarySim, fiveGConfig)
                                    break
                                }
                            }
                        }
                    }))
                }
            } catch (_: Throwable) {}

            // notifyServiceStateForPhoneId / notifyServiceState
            try {
                val methods = registryClass.declaredMethods.filter {
                    it.name == "notifyServiceStateForPhoneId" ||
                    it.name == "notifyServiceState"
                }
                for (method in methods) {
                    XposedBridge.hookMethod(method, HotSwappableHook(object : HookHandler() {
                        override val handlerName = "TelRegistry.${method.name}"
                        override fun beforeHookedMethod(param: XC_MethodHook.MethodHookParam) {
                            for (i in param.args.indices) {
                                val arg = param.args[i] ?: continue
                                if (arg.javaClass.name == "android.telephony.ServiceState") {
                                    spoofServiceState(arg, primarySim, fiveGConfig)
                                    break
                                }
                            }
                        }
                    }))
                }
            } catch (_: Throwable) {}

            log("hookTelephonyRegistry: TelephonyRegistry hooks installed")
        } catch (e: Throwable) {
            logError("hookTelephonyRegistry: Failed", e)
        }
    }

    private fun spoofServiceState(
        serviceState: Any,
        simConfig: SimMaskConfig,
        fiveGConfig: FiveGMaskConfig?
    ) {
        try {
            if (simConfig.operatorCode.isNotEmpty() && simConfig.operatorName.isNotEmpty()) {
                try {
                    serviceState.javaClass.getMethod(
                        "setOperatorName",
                        String::class.java, String::class.java, String::class.java
                    ).invoke(serviceState, simConfig.operatorName, simConfig.operatorName, simConfig.operatorCode)
                } catch (_: Throwable) {
                    setFieldSafe(serviceState, "mOperatorAlphaLong", simConfig.operatorName)
                    setFieldSafe(serviceState, "mOperatorAlphaShort", simConfig.operatorName)
                    setFieldSafe(serviceState, "mOperatorNumeric", simConfig.operatorCode)
                }
            }
            setFieldSafe(serviceState, "mVoiceRegState", 0) // STATE_IN_SERVICE
            setFieldSafe(serviceState, "mDataRegState", 0)
            if (fiveGConfig != null && isNrNetworkType(simConfig.networkType)) {
                setFieldSafe(serviceState, "mDataNetworkType", 20)
                setFieldSafe(serviceState, "mNrState", 3)
            } else {
                setFieldSafe(serviceState, "mDataNetworkType", simConfig.dataNetworkType)
            }
            setFieldSafe(serviceState, "mVoiceNetworkType", simConfig.voiceNetworkType)
        } catch (_: Throwable) {}
    }


    // ========================================================================
    // Utility Methods
    // ========================================================================

    private fun resolveSlotFromTm(tmInstance: Any): Int {
        return try {
            normalizeSlot(XposedHelpers.getIntField(tmInstance, "mSubId"))
        } catch (_: Throwable) { 0 }
    }

    private fun normalizeSlot(subId: Int): Int = when {
        subId < 0 -> 0
        subId <= 1 -> subId
        else -> subId % 2
    }

    private fun isNrNetworkType(networkType: Int): Boolean = networkType == 20

    /**
     * Safely create an instance of a class using its first declared constructor.
     * All parameters are initialized to default values (0, null, false, "").
     */
    private fun createInstanceSafe(clazz: Class<*>): Any? {
        return try {
            val constructor = clazz.declaredConstructors.firstOrNull() ?: return null
            constructor.isAccessible = true
            val args = constructor.parameterTypes.map { type ->
                when {
                    type == Int::class.javaPrimitiveType -> 0
                    type == Long::class.javaPrimitiveType -> 0L
                    type == Boolean::class.javaPrimitiveType -> false
                    type == Float::class.javaPrimitiveType -> 0f
                    type == Double::class.javaPrimitiveType -> 0.0
                    type == String::class.java -> ""
                    type == CharSequence::class.java -> "" as CharSequence
                    type.isArray -> java.lang.reflect.Array.newInstance(type.componentType!!, 0)
                    else -> null
                }
            }.toTypedArray()
            constructor.newInstance(*args)
        } catch (_: Throwable) { null }
    }

    private fun setFieldSafe(obj: Any, fieldName: String, value: Any) {
        try {
            val field = findFieldInHierarchy(obj.javaClass, fieldName) ?: return
            field.isAccessible = true
            field.set(obj, value)
        } catch (_: Throwable) {}
    }

    private fun findFieldInHierarchy(clazz: Class<*>, fieldName: String): java.lang.reflect.Field? {
        var current: Class<*>? = clazz
        while (current != null) {
            try { return current.getDeclaredField(fieldName) }
            catch (_: NoSuchFieldException) { current = current.superclass }
        }
        return null
    }

    private fun trySetBuilderInt(builder: Any, methodName: String, value: Int) {
        try {
            builder.javaClass.getMethod(methodName, Int::class.javaPrimitiveType)
                .invoke(builder, value)
        } catch (_: Throwable) {}
    }

    private fun trySetBuilderStr(builder: Any, methodName: String, value: String) {
        try {
            builder.javaClass.getMethod(methodName, String::class.java).invoke(builder, value)
        } catch (_: Throwable) {
            try {
                builder.javaClass.getMethod(methodName, CharSequence::class.java)
                    .invoke(builder, value as CharSequence)
            } catch (_: Throwable) {}
        }
    }

    /**
     * Hook a no-arg method safely, executing the action in afterHookedMethod.
     */
    private fun hookMethodSafe(
        clazz: Class<*>,
        methodName: String,
        action: (XC_MethodHook.MethodHookParam) -> Unit
    ) {
        try {
            XposedHelpers.findAndHookMethod(
                clazz, methodName,
                HotSwappableHook(object : HookHandler() {
                    override val handlerName = "${clazz.simpleName}.$methodName"
                    override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                        action(param)
                    }
                })
            )
        } catch (_: Throwable) {}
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
