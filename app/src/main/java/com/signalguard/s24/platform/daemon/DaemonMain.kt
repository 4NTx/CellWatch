package com.signalguard.s24.platform.daemon

import android.annotation.SuppressLint
import android.os.Binder
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.os.Looper
import android.os.Process
import androidx.annotation.Keep
import com.signalguard.s24.daemon.IRadioControlService
import java.lang.reflect.Method
import kotlin.system.exitProcess

/**
 * Self-contained shell daemon launched directly from the read-only installed APK via app_process:
 *
 * `CLASSPATH=$(pm path com.signalguard.s24 | head -n1 | cut -d: -f2) app_process /system/bin com.signalguard.s24.platform.daemon.DaemonMain`
 *
 * Complies with Android 14/15/16 read-only DEX restrictions and requires zero third-party apps.
 */
@Keep
object DaemonMain {

    private const val AUTHORITY = DaemonBinderProvider.AUTHORITY
    private const val CALLING_PACKAGE = RadioControlImpl.SHELL_PACKAGE
    private const val TAG_PROVIDER = "cellwatch_daemon"
    private const val USER_ID_OWNER = 0
    private const val FLAG_STOP = "--stop"

    const val START_COMMAND =
        "sh -c 'P=\$(pm path com.signalguard.s24 | head -n1 | cut -d: -f2); " +
            "nohup env CLASSPATH=\"\$P\" app_process /system/bin com.signalguard.s24.platform.daemon.DaemonMain " +
            "</dev/null >/data/local/tmp/cellwatch_daemon.log 2>&1 &'"

    const val STOP_COMMAND =
        "sh -c 'P=\$(pm path com.signalguard.s24 | head -n1 | cut -d: -f2); " +
            "CLASSPATH=\"\$P\" app_process /system/bin com.signalguard.s24.platform.daemon.DaemonMain --stop'"

    @JvmStatic
    fun main(args: Array<String>) {
        RadioControlImpl.ensureHiddenApiExempted()

        val stopMode = args.any { it == FLAG_STOP }
        if (stopMode) {
            handleStop()
            return
        }

        ensureMainLooperPrepared()

        val service = RadioControlImpl(allowExitOnDestroy = true)
        val delivered = deliverBinderToApp(service.asBinder())
        if (!delivered) {
            System.err.println("CELLWATCH_DAEMON_ERROR failed to deliver binder to $AUTHORITY")
            System.err.flush()
            exitProcess(1)
        }

        println("CELLWATCH_DAEMON_READY uid=${Process.myUid()} pid=${Process.myPid()}")
        System.out.flush()

        Looper.loop()
    }

    private fun handleStop() {
        val existing = fetchExistingBinder()
        if (existing != null) {
            runCatching { existing.destroy() }
            // Clear the provider reference in case the remote process takes time to exit.
            deliverBinderToApp(null)
        }
        println("CELLWATCH_DAEMON_STOPPED")
        System.out.flush()
        exitProcess(0)
    }

    private fun ensureMainLooperPrepared() {
        if (Looper.myLooper() == null) {
            runCatching {
                @Suppress("DEPRECATION")
                Looper.prepareMainLooper()
            }.onFailure {
                if (Looper.myLooper() == null) {
                    Looper.prepare()
                }
            }
        }
    }

    private fun deliverBinderToApp(binder: IBinder?): Boolean {
        val extras = Bundle().apply {
            if (binder != null) {
                putBinder(DaemonBinderProvider.EXTRA_BINDER, binder)
            }
        }
        val response = callProvider(DaemonBinderProvider.METHOD_PUT_BINDER, extras) ?: return false
        return if (binder != null) {
            response.getBoolean("ok", false)
        } else {
            true
        }
    }

    private fun fetchExistingBinder(): IRadioControlService? {
        val response = callProvider(DaemonBinderProvider.METHOD_GET_BINDER, Bundle()) ?: return null
        val binder = response.getBinder(DaemonBinderProvider.EXTRA_BINDER) ?: return null
        return runCatching { IRadioControlService.Stub.asInterface(binder) }.getOrNull()
    }

    @SuppressLint("PrivateApi")
    private fun callProvider(method: String, extras: Bundle): Bundle? {
        val activityManager = getActivityManager() ?: return null
        val token: IBinder = Binder()
        var acquired = false

        return try {
            val holder = getContentProviderExternal(activityManager, token) ?: return null
            acquired = true
            val provider = extractProviderFromHolder(holder) ?: return null
            invokeProviderCall(provider, method, extras)
        } catch (t: Throwable) {
            System.err.println(
                "CELLWATCH_DAEMON_IPC_ERROR method=$method cause=${t.javaClass.simpleName}: ${t.message}"
            )
            System.err.flush()
            null
        } finally {
            if (acquired) {
                removeContentProviderExternal(activityManager, token)
            }
        }
    }

    @SuppressLint("PrivateApi")
    private fun getActivityManager(): Any? {
        val fromAm = runCatching {
            val amClass = Class.forName("android.app.ActivityManager")
            amClass.getMethod("getService").invoke(null)
        }.getOrNull()
        if (fromAm != null) return fromAm

        return runCatching {
            val amNative = Class.forName("android.app.ActivityManagerNative")
            amNative.getMethod("getDefault").invoke(null)
        }.getOrNull()
    }

    private fun getContentProviderExternal(activityManager: Any, token: IBinder): Any? {
        val methods = activityManager.javaClass.methods.filter { it.name == "getContentProviderExternal" }

        // Android 10-16 signature: (String name, int userId, IBinder token, String tag)
        val fourArg = methods.firstOrNull {
            val types = it.parameterTypes
            types.size == 4 &&
                types[0] == String::class.java &&
                types[1] == Int::class.javaPrimitiveType &&
                IBinder::class.java.isAssignableFrom(types[2]) &&
                types[3] == String::class.java
        }
        if (fourArg != null) {
            return fourArg.invoke(activityManager, AUTHORITY, USER_ID_OWNER, token, TAG_PROVIDER)
        }

        // Legacy fallback: (String name, int userId, IBinder token)
        val threeArg = methods.firstOrNull {
            val types = it.parameterTypes
            types.size == 3 &&
                types[0] == String::class.java &&
                types[1] == Int::class.javaPrimitiveType &&
                IBinder::class.java.isAssignableFrom(types[2])
        }
        if (threeArg != null) {
            return threeArg.invoke(activityManager, AUTHORITY, USER_ID_OWNER, token)
        }
        return null
    }

    private fun removeContentProviderExternal(activityManager: Any, token: IBinder) {
        runCatching {
            val method = activityManager.javaClass.methods.firstOrNull {
                it.name == "removeContentProviderExternalAsUser" && it.parameterTypes.size == 3
            }
            if (method != null) {
                method.invoke(activityManager, AUTHORITY, token, USER_ID_OWNER)
                return@runCatching
            }
            val fallback = activityManager.javaClass.methods.firstOrNull {
                it.name == "removeContentProviderExternal" && it.parameterTypes.size == 2
            }
            fallback?.invoke(activityManager, AUTHORITY, token)
        }
    }

    private fun extractProviderFromHolder(holder: Any): Any? {
        return runCatching {
            val field = holder.javaClass.getField("provider")
            field.get(holder)
        }.getOrNull()
    }

    private fun invokeProviderCall(provider: Any, methodName: String, extras: Bundle): Bundle? {
        val methods = provider.javaClass.methods.filter { it.name == "call" }

        // Android 12-16 (API 31+): call(AttributionSource, String authority, String method, String arg, Bundle extras)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val attributionSource = buildShellAttributionSource()
            val api31Method = findCallMethod(
                methods = methods,
                expectedSize = 5,
                firstArgName = "android.content.AttributionSource"
            )
            if (attributionSource != null && api31Method != null) {
                return api31Method.invoke(
                    provider,
                    attributionSource,
                    AUTHORITY,
                    methodName,
                    null,
                    extras
                ) as? Bundle
            }
        }

        // Android 11 (API 30): call(String callingPkg, String attributionTag, String authority, String method, String arg, Bundle extras)
        val api30Method = methods.firstOrNull {
            val types = it.parameterTypes
            types.size == 6 &&
                types[0] == String::class.java &&
                types[1] == String::class.java &&
                types[2] == String::class.java &&
                types[3] == String::class.java &&
                types[4] == String::class.java &&
                types[5] == Bundle::class.java
        }
        if (api30Method != null) {
            return api30Method.invoke(
                provider,
                CALLING_PACKAGE,
                null,
                AUTHORITY,
                methodName,
                null,
                extras
            ) as? Bundle
        }

        // Android 10 (API 29): call(String callingPkg, String authority, String method, String arg, Bundle extras)
        val api29Method = findCallMethod(
            methods = methods,
            expectedSize = 5,
            firstArgName = "java.lang.String"
        )
        if (api29Method != null) {
            return api29Method.invoke(
                provider,
                CALLING_PACKAGE,
                AUTHORITY,
                methodName,
                null,
                extras
            ) as? Bundle
        }

        return null
    }

    private fun findCallMethod(
        methods: List<Method>,
        expectedSize: Int,
        firstArgName: String
    ): Method? {
        return methods.firstOrNull { method ->
            val types = method.parameterTypes
            types.size == expectedSize &&
                types[0].name == firstArgName &&
                types[1] == String::class.java &&
                types[2] == String::class.java &&
                types[3] == String::class.java &&
                types[4] == Bundle::class.java
        }
    }

    @SuppressLint("PrivateApi")
    private fun buildShellAttributionSource(): Any? {
        val uid = Process.myUid()
        val fromBuilder = runCatching {
            val builderClass = Class.forName("android.content.AttributionSource\$Builder")
            val builder = builderClass.getConstructor(Int::class.javaPrimitiveType).newInstance(uid)
            builderClass.getMethod("setPackageName", String::class.java)
                .invoke(builder, CALLING_PACKAGE)
            builderClass.getMethod("build").invoke(builder)
        }.getOrNull()
        if (fromBuilder != null) return fromBuilder

        return runCatching {
            val cls = Class.forName("android.content.AttributionSource")
            val ctor = cls.getConstructor(
                Int::class.javaPrimitiveType,
                String::class.java,
                String::class.java
            )
            ctor.newInstance(uid, CALLING_PACKAGE, null)
        }.getOrNull()
    }
}
