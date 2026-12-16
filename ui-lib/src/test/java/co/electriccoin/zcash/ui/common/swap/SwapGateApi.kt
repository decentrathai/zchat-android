package co.electriccoin.zcash.ui.common.swap

import co.electriccoin.zcash.ui.NavigationRouter
import co.electriccoin.zcash.ui.common.repository.SwapRepository
import co.electriccoin.zcash.ui.keystone.RouteRecordingNavigationRouter
import java.io.File
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Proxy
import java.util.Collections
import kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn

/**
 * ZC-2282 (owner W-206, replacing W-203's per-country gate): the swap gate as the ZC-2282 tests reach it, by name, so
 * they compile before the seam exists (the RED commit). Each call fails with an AssertionError naming the missing seam
 * until the fix adds it.
 *
 * The one seam, in package `co.electriccoin.zcash.ui.common.swap` (main source set):
 * - `class IsSwapAvailableUseCase(isPlayBuild: Boolean) { operator fun invoke(): Boolean }` (plain or `suspend`),
 *   answering `!isPlayBuild`; DI passes `BuildConfig.IS_PLAY_BUILD` (store true, foss false). No country, no Play
 *   Billing, no Google Play services: the Google Play build hides Swap and NEAR Pay on every install.
 */
internal object SwapGateApi {
    const val PKG = "co.electriccoin.zcash.ui.common.swap"

    fun cls(name: String): Class<*> =
        try {
            Class.forName("$PKG.$name")
        } catch (e: ClassNotFoundException) {
            throw AssertionError("missing seam: $PKG.$name (ZC-2282)", e)
        }

    // ------------------------------------------------------------------------------------------- the gate

    fun isSwapAvailableUseCase(isPlayBuild: Boolean): Any {
        val c = cls("IsSwapAvailableUseCase")
        val ctor =
            c.constructors.firstOrNull { it.parameterTypes.contentEquals(arrayOf(Boolean::class.javaPrimitiveType)) }
                ?: throw AssertionError(
                    "missing seam: IsSwapAvailableUseCase(isPlayBuild: Boolean) (W-206: the build flag alone decides; " +
                        "constructors now: ${c.constructors.map { k -> k.parameterTypes.map { it.simpleName } }})",
                )
        return ctor.newInstance(isPlayBuild)
    }

    /** Calls `invoke()` of the gate, plain or suspend. */
    suspend fun available(useCase: Any): Boolean {
        val plain = useCase.javaClass.methods.firstOrNull { it.name == "invoke" && it.parameterCount == 0 }
        if (plain != null) return unwrap { plain.invoke(useCase) } as Boolean
        val method =
            useCase.javaClass.methods.firstOrNull {
                it.name == "invoke" &&
                    it.parameterCount == 1 &&
                    it.parameterTypes[0] == kotlin.coroutines.Continuation::class.java
            } ?: throw AssertionError("missing seam: operator fun IsSwapAvailableUseCase.invoke(): Boolean")
        return suspendCoroutineUninterceptedOrReturn<Any?> { cont -> unwrap { method.invoke(useCase, cont) } } as Boolean
    }

    // ------------------------------------------------------------------------------------------- product calls

    /** Calls `invoke()` of a navigation use case, suspend or not. */
    suspend fun invokeEntry(target: Any) {
        val plain = target.javaClass.methods.firstOrNull { it.name == "invoke" && it.parameterCount == 0 }
        if (plain != null) {
            unwrap { plain.invoke(target) }
            return
        }
        val suspending =
            target.javaClass.methods.firstOrNull {
                it.name == "invoke" &&
                    it.parameterCount == 1 &&
                    it.parameterTypes[0] == kotlin.coroutines.Continuation::class.java
            } ?: throw AssertionError("${target.javaClass.simpleName} has no invoke()")
        suspendCoroutineUninterceptedOrReturn<Any?> { cont -> unwrap { suspending.invoke(target, cont) } }
    }

    /** Builds [type] through its one public constructor, giving each parameter from [given] by type, else fails. */
    fun <T> build(
        type: Class<T>,
        given: Map<Class<*>, Any>,
    ): T {
        val ctor =
            type.constructors.filter { !it.isSynthetic }.maxByOrNull { it.parameterCount }
                ?: throw AssertionError("${type.simpleName} has no public constructor")
        val args =
            ctor.parameterTypes.map { p ->
                given.entries.firstOrNull { (k, _) -> p.isAssignableFrom(k) || p == k }?.value
                    ?: throw AssertionError(
                        "${type.simpleName}(${ctor.parameterTypes.joinToString { it.simpleName }}): no test value for ${p.simpleName}",
                    )
            }
        @Suppress("UNCHECKED_CAST")
        return ctor.newInstance(*args.toTypedArray()) as T
    }

    fun requireGateParameter(type: Class<*>) {
        val gate = cls("IsSwapAvailableUseCase")
        val takesIt = type.constructors.any { c -> c.parameterTypes.any { it == gate } }
        if (!takesIt) {
            throw AssertionError("missing seam: ${type.simpleName} takes no IsSwapAvailableUseCase (ZC-2282: it must ask the gate)")
        }
    }

    private inline fun unwrap(call: () -> Any?): Any? =
        try {
            call()
        } catch (e: InvocationTargetException) {
            throw e.targetException
        }

    // ------------------------------------------------------------------------------------------- fakes

    /** A [SwapRepository] that records every call by name; reads return empty values. */
    class RecordingSwapRepository {
        val calls: MutableList<String> = Collections.synchronizedList(mutableListOf())

        val proxy: SwapRepository =
            Proxy.newProxyInstance(SwapRepository::class.java.classLoader, arrayOf(SwapRepository::class.java)) { p, method, args ->
                when (method.name) {
                    "hashCode" -> System.identityHashCode(p)
                    "equals" -> p === args?.get(0)
                    "toString" -> "RecordingSwapRepository"
                    else -> {
                        calls += method.name
                        when {
                            method.returnType == Void.TYPE -> null
                            kotlinx.coroutines.flow.StateFlow::class.java.isAssignableFrom(method.returnType) ->
                                kotlinx.coroutines.flow.MutableStateFlow<Any?>(null)
                            // a suspend fun (requestRefreshAssetsOnce): Unit
                            args?.lastOrNull() is kotlin.coroutines.Continuation<*> -> Unit
                            else -> null
                        }
                    }
                }
            } as SwapRepository
    }

    /** A proxy of interface [iface] that records each call's name into [calls] and returns null/Unit. */
    fun <T> recording(
        iface: Class<T>,
        calls: MutableList<String>,
    ): T {
        @Suppress("UNCHECKED_CAST")
        return Proxy.newProxyInstance(iface.classLoader, arrayOf(iface)) { p, method, args ->
            when (method.name) {
                "hashCode" -> System.identityHashCode(p)
                "equals" -> p === args?.get(0)
                "toString" -> "Recording${iface.simpleName}"
                else -> {
                    calls += "${iface.simpleName}.${method.name}"
                    if (args?.lastOrNull() is kotlin.coroutines.Continuation<*>) Unit else null
                }
            }
        } as T
    }

    fun router() = RouteRecordingNavigationRouter()

    val NavigationRouterType: Class<NavigationRouter> = NavigationRouter::class.java

    // ------------------------------------------------------------------------------------------- sources

    fun repoRoot(): File {
        var dir: File? = File("").absoluteFile
        while (dir != null && !(File(dir, "gradle.properties").isFile && File(dir, "README.md").isFile)) {
            dir = dir.parentFile
        }
        return dir ?: throw AssertionError("repo root not found above ${File("").absolutePath}")
    }

    fun mainSource(relative: String): String {
        val f = File(repoRoot(), "ui-lib/src/main/java/co/electriccoin/zcash/$relative")
        if (!f.isFile) throw AssertionError("source not found: $f")
        return f.readText()
    }
}
