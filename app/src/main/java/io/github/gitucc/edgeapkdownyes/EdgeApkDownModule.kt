// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.gitucc.edgeapkdownyes

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import io.github.libxposed.api.XposedInterface.ExceptionMode
import io.github.libxposed.api.XposedInterface.HookHandle
import io.github.libxposed.api.XposedInterface.Hooker
import io.github.libxposed.api.XposedModule
import io.github.libxposed.api.XposedModuleInterface.HotReloadedParam
import io.github.libxposed.api.XposedModuleInterface.HotReloadingParam
import io.github.libxposed.api.XposedModuleInterface.ModuleLoadedParam
import io.github.libxposed.api.XposedModuleInterface.PackageReadyParam
import java.lang.ref.WeakReference
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.util.concurrent.ConcurrentHashMap

class EdgeApkDownModule : XposedModule() {

    private companion object {
        const val TAG = "EdgeApkDownYes"
        const val CHROME_SPLIT_NAME = "chrome"

        const val HOOK_ID_MODAL_SHOW = "modal_dialog_show"
        const val HOOK_ID_DANGEROUS_SHOW = "dangerous_download_show"
        const val HOOK_ID_BUNDLE_CONTEXT = "bundle_split_context"
        const val HOOK_ID_BUNDLE_CLASSLOADER = "bundle_split_classloader"

        const val CLASS_BUNDLE_UTILS = "org.chromium.base.BundleUtils"
        const val CLASS_MODAL_DIALOG_BRIDGE = "org.chromium.ui.modaldialog.ModalDialogManagerBridge"
        const val CLASS_PROPERTY_MODEL = "org.chromium.ui.modelutil.PropertyModel"
        const val CLASS_CALLBACK = "org.chromium.base.Callback"
        const val CLASS_DANGEROUS_BRIDGE =
            "org.chromium.chrome.browser.download.DangerousDownloadDialogBridge"

        const val ACCEPT_DIALOG_RESULT = 1
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val pendingApkDownloads = ConcurrentHashMap<String, WeakReference<Any>>()
    private val bootstrapHandles = mutableListOf<HookHandle>()
    private val installLock = Any()

    @Volatile
    private var dangerousHookInstalled = false

    @Volatile
    private var mainProcessName: String? = null

    @Volatile
    private var baseTypes: BaseTypes? = null

    private fun isMainBrowserProcess(isSystemServer: Boolean, processName: String): Boolean {
        return !isSystemServer &&
            !processName.contains(':') &&
            !processName.endsWith("_zygote") &&
            !processName.endsWith("_zygote_native")
    }

    override fun onModuleLoaded(param: ModuleLoadedParam) {
        if (!isMainBrowserProcess(param.isSystemServer, param.processName)) {
            mainProcessName = null
            return
        }
        mainProcessName = param.processName
        log(
            Log.INFO,
            TAG,
            "loaded in ${param.processName} ($frameworkName $frameworkVersion, API $apiVersion)"
        )
    }

    override fun onPackageReady(param: PackageReadyParam) {
        if (!param.isFirstPackage || param.packageName != mainProcessName) {
            return
        }

        val baseClassLoader = param.classLoader
        val resolved = resolveBaseTypes(baseClassLoader) ?: run {
            log(Log.ERROR, TAG, "failed to resolve base Chromium types")
            return
        }
        baseTypes = resolved

        if (!installModalShowHook(baseClassLoader, resolved.propertyModelClass)) {
            return
        }

        if (tryInstallDangerousHook(baseClassLoader)) {
            return
        }

        installSplitBootstrapHooks(baseClassLoader)
    }

    override fun onHotReloading(param: HotReloadingParam): Boolean {
        mainHandler.removeCallbacksAndMessages(null)
        pendingApkDownloads.clear()
        synchronized(installLock) {
            bootstrapHandles.clear()
        }
        log(Log.INFO, TAG, "onHotReloading: ready")
        return true
    }

    override fun onHotReloaded(param: HotReloadedParam) {
        val currentProcess = if (isMainBrowserProcess(param.isSystemServer, param.processName)) {
            param.processName
        } else {
            null
        }
        mainProcessName = currentProcess

        val oldHandles = param.oldHookHandles
        if (currentProcess == null || oldHandles.isEmpty()) {
            return
        }

        val hasDangerousHook = oldHandles.any { it.id == HOOK_ID_DANGEROUS_SHOW }
        synchronized(installLock) {
            dangerousHookInstalled = hasDangerousHook
        }

        var resolved: BaseTypes? = null
        for (handle in oldHandles) {
            val loader = handle.executable.declaringClass.classLoader ?: continue
            resolved = resolveBaseTypes(loader)
            if (resolved != null) {
                break
            }
        }
        baseTypes = resolved
        if (resolved == null) {
            log(Log.ERROR, TAG, "onHotReloaded: failed to resolve base types")
        }

        var replaced = 0
        var unhooked = 0
        for (handle in oldHandles) {
            when (handle.id) {
                HOOK_ID_MODAL_SHOW -> {
                    handle.replaceHook(createModalShowHooker())
                    replaced++
                }

                HOOK_ID_DANGEROUS_SHOW -> {
                    handle.replaceHook(createDangerousShowHooker())
                    replaced++
                }

                HOOK_ID_BUNDLE_CONTEXT, HOOK_ID_BUNDLE_CLASSLOADER -> {
                    if (hasDangerousHook) {
                        handle.unhook()
                        unhooked++
                    } else {
                        val newHandle = handle.replaceHook(createBundleHooker())
                        synchronized(installLock) {
                            if (dangerousHookInstalled) {
                                newHandle.unhook()
                                unhooked++
                            } else {
                                bootstrapHandles.add(newHandle)
                                replaced++
                            }
                        }
                    }
                }

                else -> {
                    handle.unhook()
                    unhooked++
                }
            }
        }

        log(
            Log.INFO,
            TAG,
            "onHotReloaded: $currentProcess, replaced=$replaced, unhooked=$unhooked, dangerousHook=$hasDangerousHook"
        )
    }

    private fun resolveBaseTypes(classLoader: ClassLoader): BaseTypes? {
        return try {
            val pmClass = Class.forName(CLASS_PROPERTY_MODEL, false, classLoader)
            val cbClass = Class.forName(CLASS_CALLBACK, false, classLoader)
            val onResult = cbClass.getDeclaredMethod("onResult", Any::class.java).apply {
                isAccessible = true
            }
            BaseTypes(pmClass, cbClass, onResult)
        } catch (e: Exception) {
            log(Log.WARN, TAG, "resolveBaseTypes failed on $classLoader: ${e.message}")
            null
        }
    }

    private fun installModalShowHook(classLoader: ClassLoader, pmClass: Class<*>): Boolean {
        return try {
            val bridgeClass = Class.forName(CLASS_MODAL_DIALOG_BRIDGE, false, classLoader)
            val managerClass = bridgeClass.declaredFields
                .firstOrNull { field ->
                    val type = field.type
                    !type.isPrimitive &&
                        !type.name.startsWith("java.") &&
                        !type.name.startsWith("org.jni_zero.")
                }?.type ?: run {
                log(Log.ERROR, TAG, "ModalDialogManager field not found on $CLASS_MODAL_DIALOG_BRIDGE")
                return false
            }

            val showMethod = managerClass.declaredMethods.firstOrNull { method ->
                method.returnType == Void.TYPE && isModalShowSignature(method.parameterTypes, pmClass)
            } ?: run {
                log(Log.ERROR, TAG, "ModalDialogManager.showDialog not found on ${managerClass.name}")
                return false
            }

            hook(showMethod)
                .setId(HOOK_ID_MODAL_SHOW)
                .setExceptionMode(ExceptionMode.PROTECTIVE)
                .intercept(createModalShowHooker())

            log(Log.INFO, TAG, "hooked ${managerClass.name}.${showMethod.name}")
            true
        } catch (e: Exception) {
            log(Log.ERROR, TAG, "failed to hook ModalDialogManager", e)
            false
        }
    }

    private fun isModalShowSignature(paramTypes: Array<Class<*>>, pmClass: Class<*>): Boolean {
        if (paramTypes.size != 4) return false
        var intCount = 0
        var boolCount = 0
        var pmCount = 0
        for (type in paramTypes) {
            when (type) {
                Int::class.javaPrimitiveType -> intCount++
                Boolean::class.javaPrimitiveType -> boolCount++
                pmClass -> pmCount++
                else -> return false
            }
        }
        return intCount == 2 && boolCount == 1 && pmCount == 1
    }

    private fun installSplitBootstrapHooks(baseClassLoader: ClassLoader) {
        try {
            val bundleUtilsClass = Class.forName(CLASS_BUNDLE_UTILS, false, baseClassLoader)

            // If split_chrome is already cached in BundleUtils, hook it right away.
            for (field in bundleUtilsClass.declaredFields) {
                if (!Modifier.isStatic(field.modifiers) || !Map::class.java.isAssignableFrom(field.type)) {
                    continue
                }
                field.isAccessible = true
                val cached = (field.get(null) as? Map<*, *>)?.get(CHROME_SPLIT_NAME) as? ClassLoader
                if (cached != null && tryInstallDangerousHook(cached)) {
                    return
                }
            }

            val bundleHooker = createBundleHooker()
            for (method in bundleUtilsClass.declaredMethods) {
                if (!Modifier.isStatic(method.modifiers)) continue
                val params = method.parameterTypes
                if (params.size != 1 || params[0] != String::class.java) continue

                val hookId = when (method.returnType) {
                    Context::class.java -> HOOK_ID_BUNDLE_CONTEXT
                    ClassLoader::class.java -> HOOK_ID_BUNDLE_CLASSLOADER
                    else -> continue
                }

                val handle = hook(method)
                    .setId(hookId)
                    .setExceptionMode(ExceptionMode.PROTECTIVE)
                    .intercept(bundleHooker)

                synchronized(installLock) {
                    if (dangerousHookInstalled) {
                        handle.unhook()
                        return
                    }
                    bootstrapHandles.add(handle)
                }
                log(Log.INFO, TAG, "hooked bootstrap ${bundleUtilsClass.name}.${method.name} ($hookId)")
            }
        } catch (e: Exception) {
            log(Log.ERROR, TAG, "failed to hook BundleUtils", e)
        }
    }

    private fun createBundleHooker(): Hooker = Hooker { chain ->
        val result = chain.proceed()
        if (!dangerousHookInstalled && chain.args.firstOrNull() == CHROME_SPLIT_NAME) {
            val splitLoader = when (result) {
                is ClassLoader -> result
                is Context -> result.classLoader
                else -> null
            }
            if (splitLoader != null && tryInstallDangerousHook(splitLoader)) {
                unhookBootstrap()
            }
        }
        result
    }

    private fun unhookBootstrap() {
        val handles = synchronized(installLock) {
            bootstrapHandles.toList().also { bootstrapHandles.clear() }
        }
        handles.forEach { it.unhook() }
    }

    private fun tryInstallDangerousHook(classLoader: ClassLoader): Boolean {
        if (dangerousHookInstalled) return true
        synchronized(installLock) {
            if (dangerousHookInstalled) return true

            val bridgeClass = try {
                Class.forName(CLASS_DANGEROUS_BRIDGE, false, classLoader)
            } catch (_: ClassNotFoundException) {
                return false
            }

            val showMethod = bridgeClass.declaredMethods.firstOrNull { method ->
                method.name == "showDialog" &&
                    method.returnType == Void.TYPE &&
                    method.parameterTypes.size >= 3 &&
                    method.parameterTypes[1] == String::class.java &&
                    method.parameterTypes[2] == String::class.java
            } ?: run {
                log(Log.ERROR, TAG, "showDialog not found on $CLASS_DANGEROUS_BRIDGE")
                return false
            }

            hook(showMethod)
                .setId(HOOK_ID_DANGEROUS_SHOW)
                .setExceptionMode(ExceptionMode.PROTECTIVE)
                .intercept(createDangerousShowHooker())

            dangerousHookInstalled = true
            log(Log.INFO, TAG, "hooked $CLASS_DANGEROUS_BRIDGE.${showMethod.name}")
            return true
        }
    }

    private fun createDangerousShowHooker(): Hooker = Hooker { chain ->
        val bridge = chain.thisObject
        val args = chain.args
        val downloadGuid = args.getOrNull(1) as? String
        val fileName = args.getOrNull(2) as? String
        val isDangerous = args.size < 7 || args[6] == true

        val tracked = bridge != null &&
            isDangerous &&
            !downloadGuid.isNullOrEmpty() &&
            !fileName.isNullOrEmpty() &&
            fileName.trim().endsWith(".apk", ignoreCase = true)

        if (tracked) {
            pendingApkDownloads.values.removeIf { it.get() == null }
            pendingApkDownloads[downloadGuid] = WeakReference(bridge)
            log(Log.INFO, TAG, "tracked dangerous APK download: $fileName (guid=$downloadGuid)")
        }

        try {
            chain.proceed()
        } finally {
            if (tracked &&
                pendingApkDownloads.containsKey(downloadGuid) &&
                bridgeMaps(bridge).none { it.containsKey(downloadGuid) }
            ) {
                pendingApkDownloads.remove(downloadGuid)
            }
        }
    }

    private fun createModalShowHooker(): Hooker = Hooker { chain ->
        if (pendingApkDownloads.isEmpty()) {
            return@Hooker chain.proceed()
        }

        val types = baseTypes ?: return@Hooker chain.proceed()
        val propertyModel = chain.args.firstOrNull { types.propertyModelClass.isInstance(it) }
            ?: return@Hooker chain.proceed()
        val modalDialogManager = chain.thisObject ?: return@Hooker chain.proceed()

        val match = findMatchingPendingDialog(modalDialogManager, propertyModel, types.callbackClass)
            ?: return@Hooker chain.proceed()

        pendingApkDownloads.remove(match.guid)
        for (field in match.uiRefFields) {
            field.set(match.dialogObj, null)
        }

        mainHandler.post {
            try {
                if (match.activeMap[match.guid] !== match.dialogObj) {
                    log(Log.INFO, TAG, "skipped auto-accept; dialog already dismissed (guid=${match.guid})")
                    return@post
                }
                val callback = match.callbackField.get(match.dialogObj) ?: return@post
                match.callbackField.set(match.dialogObj, null)
                types.onResultMethod.invoke(callback, ACCEPT_DIALOG_RESULT)
                log(Log.INFO, TAG, "auto-accepted dangerous APK download (guid=${match.guid})")
            } catch (t: Throwable) {
                log(Log.ERROR, TAG, "auto-accept failed (guid=${match.guid})", t)
            }
        }

        null
    }

    private fun bridgeMaps(bridge: Any): List<Map<*, *>> {
        val maps = mutableListOf<Map<*, *>>()
        for (field in bridge.javaClass.declaredFields) {
            if (!Map::class.java.isAssignableFrom(field.type)) continue
            field.isAccessible = true
            val map = field.get(bridge) as? Map<*, *> ?: continue
            maps.add(map)
        }
        return maps
    }

    private fun findMatchingPendingDialog(
        modalDialogManager: Any,
        propertyModel: Any,
        callbackClass: Class<*>
    ): MatchedDialog? {
        val iterator = pendingApkDownloads.entries.iterator()
        while (iterator.hasNext()) {
            val (guid, bridgeRef) = iterator.next()
            val bridge = bridgeRef.get()
            if (bridge == null) {
                iterator.remove()
                continue
            }

            for (map in bridgeMaps(bridge)) {
                val dialogObj = map[guid] ?: continue
                val match = matchDialog(
                    guid,
                    map,
                    dialogObj,
                    modalDialogManager,
                    propertyModel,
                    callbackClass
                )
                if (match != null) {
                    return match
                }
            }
        }
        return null
    }

    private fun matchDialog(
        guid: String,
        activeMap: Map<*, *>,
        dialogObj: Any,
        modalDialogManager: Any,
        propertyModel: Any,
        callbackClass: Class<*>
    ): MatchedDialog? {
        var matchesModel = false
        var callbackField: Field? = null
        val uiRefFields = mutableListOf<Field>()

        for (field in dialogObj.javaClass.declaredFields) {
            if (Modifier.isStatic(field.modifiers)) continue
            field.isAccessible = true
            val value = field.get(dialogObj) ?: continue
            if (value === propertyModel) {
                matchesModel = true
                uiRefFields.add(field)
            } else if (value === modalDialogManager) {
                uiRefFields.add(field)
            }
            if (callbackField == null && callbackClass.isInstance(value)) {
                callbackField = field
            }
        }

        if (!matchesModel || callbackField == null) {
            return null
        }
        return MatchedDialog(guid, activeMap, dialogObj, callbackField, uiRefFields)
    }

    private class BaseTypes(
        val propertyModelClass: Class<*>,
        val callbackClass: Class<*>,
        val onResultMethod: Method
    )

    private class MatchedDialog(
        val guid: String,
        val activeMap: Map<*, *>,
        val dialogObj: Any,
        val callbackField: Field,
        val uiRefFields: List<Field>
    )
}
