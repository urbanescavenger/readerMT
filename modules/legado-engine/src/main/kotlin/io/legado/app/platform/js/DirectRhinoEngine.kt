@file:Suppress("unused", "MemberVisibilityCanBePrivate")

package io.legado.app.platform.js

import com.google.gson.reflect.TypeToken
import io.legado.app.exception.NoStackTraceException
import io.legado.app.help.LruCache
import io.legado.app.help.http.newCallStrResponse
import io.legado.app.help.http.okHttpClient
import io.legado.app.platform.Platform
import io.legado.app.utils.GSON
import io.legado.app.utils.MD5Utils
import io.legado.app.utils.isAbsUrl
import io.legado.app.utils.isJsonObject
import kotlinx.coroutines.runBlocking
import org.mozilla.javascript.ConsString
import org.mozilla.javascript.Context
import org.mozilla.javascript.ContextFactory
import org.mozilla.javascript.NativeObject
import org.mozilla.javascript.Script
import org.mozilla.javascript.Scriptable
import org.mozilla.javascript.Undefined
import org.mozilla.javascript.Wrapper
import java.io.File
import java.io.StringReader
import java.lang.ref.WeakReference
import kotlin.coroutines.CoroutineContext

/** 私有 ContextFactory(ES6 + 解释器模式)。不注册为 JVM 全局,见 [DirectRhinoEngine] 注释。 */
private class DirectContextFactory : ContextFactory() {
    override fun makeContext(): Context {
        val cx = super.makeContext()
        cx.languageVersion = Context.VERSION_ES6
        cx.setInterpretedMode(true)
        // 加固(ClassShutter/WrapFactory)与 instructionObserverThreshold/maxInterpreterStackDepth
        // deferred —— 书源 JS parity 不依赖;服务器对不可信源前需补回。
        return cx
    }
}

private val directContextFactory = DirectContextFactory()

/**
 * 引擎自带 [RhinoEngine] 实现:直连 `org.mozilla.javascript`(rhino),纯 JVM,无 Android。
 *
 * 作为 app `RhinoAndroidEngine`(`com.script.*`,Android 库 `:modules:rhino`)的对等替代,
 * 是 Phase 1c switchover 把 app 默认 JS 引擎切到直连 rhino 的前置;也是服务端
 * `:server` 的 JS 引擎。语义对齐 app 的 `com.script.rhino.RhinoScriptEngine` +
 * app 侧 `io.legado.app.model.SharedJsScope`(共享作用域),parity 验留 §5c。
 *
 * **设计要点**(勘探自 `:modules:rhino` 与 app `SharedJsScope.kt`):
 * - **ContextFactory**:[DirectContextFactory] 设 `VERSION_ES6` + `setInterpretedMode(true)`
 *   (解释器模式,避免 JVM 字节码生成/类加载器问题)。**不调用 `ContextFactory.initGlobal`**:
 *   该方法是 JVM 全局且只允许设置一次,app 侧旧 `com.script.rhino.RhinoScriptEngine` 初始化时
 *   也会 `initGlobal`,两者谁后初始化谁抛 `IllegalStateException`(Phase 1c 后 app 启动即
 *   出现 `ExceptionInInitializerError`)。这里改为每个入口显式 `directContextFactory.enterContext()`
 *   + `Context.exit()`(rhino 1.8.1 提供 `ContextFactory.enterContext()`),完全绕开全局状态,
 *   两个引擎各自独立、互不干扰。
 * - **不**设 ClassShutter/WrapFactory(加固,deferred;书源 JS parity 不依赖)。
 * - **共享作用域**:`getOrCreateSharedScope(srcKey, initJs)` 按 srcKey 缓存一个 `NativeObject`
 *   scope(`prototype = cx.initStandardObjects()`),把 `initJs`(裸 JS 源)`eval` 注入后
 *   `preventExtensions()`,对应 app `SharedJsScope.getScope`。子 eval 不调 `getRuntimeScope`,
 *   而是 `bindings.prototypeScope = sharedScope`(链:bindings→sharedScope→standardGlobal)。
 * - **JSON-map jsLib**(`initJs` 是 name→URL JSON,多文件库源):逐个 OkHttp 下载 +
 *   `Platform.context.cacheDir/shareJs` 磁盘缓存后注入(镜像 app `SharedJsScope.getScope`);
 *   `removeSharedScope` 只清内存 scopeMap,磁盘缓存条目不随删除(轻微遗留,可接受)。
 * - **cancellation**:本批只接 [ctxHolder] ThreadLocal([currentCoroutineContext] 供 JsExtensions
 *   HTTP/WebView 做 `ensureActive`/`runBlocking`);mid-eval 指令级 cancel
 *   (`instructionObserverThreshold`+`observeInstructionCount`+`ensureActive`)留后续(配合 §5c 压测)。
 * - **结果 unwrap**:[unwrap] 镜像 app `unwrapReturnValue`(Wrapper→unwrap、ConsString→toString、Undefined→null)。
 */
object DirectRhinoEngine : RhinoEngine {

    /** 共享 standardGlobal(懒建,供 DirectScriptBindings 默认原型)。 */
    private val standardGlobal: Scriptable by lazy {
        val cx = directContextFactory.enterContext()
        try {
            cx.initStandardObjects()
        } finally {
            Context.exit()
        }
    }

    /** 当前 JS 执行的协程上下文(ThreadLocal;[currentCoroutineContext] 读;eval/+ctx 期间 set)。 */
    private val ctxHolder = ThreadLocal<CoroutineContext?>()

    /** 共享作用域缓存:srcKey → WeakReference<scope>。对应 app `SharedJsScope.scopeMap`(LruCache 16)。 */
    private val scopeMap = LruCache<String, WeakReference<Scriptable>>(16)

    // ---------- RhinoEngine SPI ----------

    override fun newBindings(): ScriptBindings = DirectScriptBindings()

    override fun getRuntimeScope(bindings: ScriptBindings): Any {
        val cx = directContextFactory.enterContext()
        try {
            bindings.prototypeScope = cx.initStandardObjects()
            return bindings
        } finally {
            Context.exit()
        }
    }

    override fun eval(js: String, bindings: ScriptBindings): Any? =
        eval(js, getRuntimeScope(bindings))

    override fun eval(js: String, scope: Any): Any? {
        val cx = directContextFactory.enterContext()
        try {
            val r = cx.evaluateReader(scope as Scriptable, StringReader(js), "<eval>", 1, null)
            return unwrap(r)
        } finally {
            Context.exit()
        }
    }

    override fun eval(js: String, scope: Any, coroutineContext: CoroutineContext): Any? {
        ctxHolder.set(coroutineContext)
        try {
            return eval(js, scope)
        } finally {
            ctxHolder.remove()
        }
    }

    override fun compile(js: String): CompiledScript {
        val cx = directContextFactory.enterContext()
        try {
            val scr = cx.compileReader(StringReader(js), "<compile>", 1, null)
            return DirectCompiledScript(scr)
        } finally {
            Context.exit()
        }
    }

    override fun currentCoroutineContext(): CoroutineContext? = ctxHolder.get()

    override fun getOrCreateSharedScope(srcKey: String, initJs: String?): Any? {
        if (initJs.isNullOrBlank()) return null
        scopeMap[srcKey]?.get()?.let { return it }
        val scope = DirectScriptBindings()
        val cx = directContextFactory.enterContext()
        try {
            scope.prototypeScope = cx.initStandardObjects()
            if (initJs.isJsonObject()) {
                // JSON-map jsLib(name→URL 映射,多文件库源):逐个下载(OkHttp)+磁盘缓存后注入,
                // 镜像 app SharedJsScope.getScope。
                val jsMap: Map<String, String> = GSON.fromJson(
                    initJs,
                    TypeToken.getParameterized(
                        Map::class.java, String::class.java, String::class.java
                    ).type
                )
                jsMap.values.forEach { value ->
                    if (value.isAbsUrl()) {
                        cx.evaluateReader(
                            scope, StringReader(getCachedJsLib(value)), "<jsLib:$srcKey>", 1, null
                        )
                    }
                }
            } else {
                cx.evaluateReader(scope, StringReader(initJs), "<jsLib:$srcKey>", 1, null)
            }
            scope.preventExtensions()
        } finally {
            Context.exit()
        }
        scopeMap.put(srcKey, WeakReference(scope))
        return scope
    }

    /** JSON-map jsLib 单个 URL 的下载+磁盘缓存(镜像 app SharedJsScope 的 ACache 语义)。 */
    private fun getCachedJsLib(value: String): String {
        val file = File(File(Platform.context.cacheDir, "shareJs"), MD5Utils.md5Encode(value))
        if (file.exists()) {
            file.readText().takeIf { it.isNotBlank() }?.let { return it }
        }
        val js = runBlocking { okHttpClient.newCallStrResponse { url(value) }.body }
        if (js.isNullOrBlank()) {
            throw NoStackTraceException("下载jsLib-$value 失败")
        }
        file.parentFile?.mkdirs()
        file.writeText(js)
        return js
    }

    override fun getOrCreateSharedScope(
        srcKey: String,
        initJs: String?,
        coroutineContext: CoroutineContext
    ): Any? {
        ctxHolder.set(coroutineContext)
        try {
            return getOrCreateSharedScope(srcKey, initJs)
        } finally {
            ctxHolder.remove()
        }
    }

    override fun removeSharedScope(srcKey: String?) {
        if (srcKey.isNullOrEmpty()) return
        scopeMap.remove(srcKey)
    }

    // ---------- 内部:结果 unwrap ----------

    /** 镜像 app `RhinoScriptEngine.unwrapReturnValue`。 */
    private fun unwrap(result: Any?): Any? {
        var r = result
        if (r is Wrapper) r = r.unwrap()
        if (r is ConsString) r = r.toString()
        return if (r is Undefined) null else r
    }

    // ---------- 内部:ScriptBindings 实现(NativeObject,可直接作 Scriptable scope) ----------

    /**
     * [ScriptBindings] 实现:`class : NativeObject()`,可直接作为 eval 的 scope(对应 app
     * `com.script.ScriptBindings : NativeObject()`)。AnalyzeRule 共享作用域分支 `scope = bindings`
     * 要求 bindings 即 Scriptable,故必须继承 NativeObject 而非组合。
     *
     * [prototypeScope] 委托 `super.setPrototype/getPrototype`(命名避开 NativeObject 的
     * `prototype: Scriptable` 返回类型 widening override 冲突)。声明于 init 之前以避免
     * "Variable cannot be initialized before declaration"。
     */
    private class DirectScriptBindings : NativeObject(), ScriptBindings {
        override var prototypeScope: Any?
            get() = super.getPrototype()
            set(value) { super.setPrototype(value as? Scriptable) }

        init {
            // 默认原型 = 懒建共享 standardGlobal(对应 app ScriptBindings 的 topLevelScope);
            // getRuntimeScope/getOrCreateSharedScope 会覆盖为各自的 standardGlobal/sharedScope。
            prototypeScope = standardGlobal
        }

        override operator fun set(key: String, value: Any?) {
            val cx = directContextFactory.enterContext()
            try {
                put(key, this, Context.javaToJS(value, this))
            } finally {
                Context.exit()
            }
        }

        // ScriptableObject 无单参 get(String);显式实现接口,委托 2 参 get(key, start)。
        override operator fun get(key: String): Any? = get(key, this)

        // putAll 不在 SPI(NativeObject 继承的 putAll(Map) 与 SPI 的 Map<String,Any?> 同 JVM
        // 签名冲突,且引擎调用方只用 set 运算符,故 SPI 不声明 putAll)。
    }

    // ---------- 内部:CompiledScript 实现 ----------

    private class DirectCompiledScript(private val script: Script) : CompiledScript {
        override fun eval(bindings: ScriptBindings): Any? =
            eval(getRuntimeScope(bindings))

        override fun eval(scope: Any): Any? {
            val cx = directContextFactory.enterContext()
            try {
                return unwrap(script.exec(cx, scope as Scriptable))
            } finally {
                Context.exit()
            }
        }

        override fun eval(scope: Any, coroutineContext: CoroutineContext): Any? {
            ctxHolder.set(coroutineContext)
            try {
                return eval(scope)
            } finally {
                ctxHolder.remove()
            }
        }
    }
}