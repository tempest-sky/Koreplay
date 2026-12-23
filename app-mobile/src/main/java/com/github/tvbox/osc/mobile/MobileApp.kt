package com.github.tvbox.osc.mobile

import android.os.Handler
import android.os.Looper
import android.util.Log
import android.webkit.WebView
import android.widget.Toast
import coil3.ImageLoader
import coil3.SingletonImageLoader
import coil3.network.ktor3.KtorNetworkFetcherFactory
import com.github.tvbox.osc.api.ApiConfig
import com.github.tvbox.osc.base.App
import com.github.tvbox.osc.mobile.bootstrap.RestoreRestartActivity
import com.github.tvbox.osc.mobile.node.NodeJsApiStore
import com.github.tvbox.osc.mobile.node.NodeJsSpiderService
import com.github.tvbox.osc.mobile.node.NodeSpiderRegistry
import com.github.tvbox.osc.mobile.node.NodeUiEvents
import com.github.tvbox.osc.mobile.security.ReleaseIntegrity
import com.github.tvbox.osc.security.ExecutionGuard
import com.github.tvbox.osc.server.ControlManager
import com.github.tvbox.osc.util.HawkConfig
import com.orhanobut.hawk.Hawk
import io.ktor.client.HttpClient
import io.ktor.client.engine.android.Android
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import okio.Path.Companion.toPath

class MobileApp : App() {

    @org.greenrobot.eventbus.Subscribe(threadMode = org.greenrobot.eventbus.ThreadMode.MAIN)
    fun onPushEvent(event: com.github.tvbox.osc.event.RefreshEvent) {
        if (event.type == com.github.tvbox.osc.event.RefreshEvent.TYPE_PUSH_URL) {
            MainActivity.enqueuePush(event.obj as? String)
        }
    }

    override fun attachBaseContext(base: android.content.Context) {
        super.attachBaseContext(base)
        if (RestoreRestartActivity.isRestartProcess(base)) return
        try {
            com.github.tvbox.osc.mobile.bootstrap.CapabilityBootstrap.install(this)
        } catch (error: Exception) {
            ReleaseIntegrity.recordFailure("准备启动组件和插件", "启动组件加载失败", error)
        } catch (error: LinkageError) {
            ReleaseIntegrity.recordFailure("准备启动组件和插件", "启动组件加载失败", error)
        }
    }

    override fun onCreate() {
        if (RestoreRestartActivity.isRestartProcess(this)) return
        if (ReleaseIntegrity.failure != null) return
        if (!ReleaseIntegrity.initialize(this)) return
        ExecutionGuard.install { ReleaseIntegrity.requireCapability(it) }
        if (!com.github.tvbox.osc.mobile.bootstrap.CapabilityBootstrap.hasCapability("ui")) {
            // The installer shares appearance preferences with the optional UI.
            Hawk.init(this).build()
            return
        }
        // 先把 WebView provider 初始化好再挂插件资源：动态挂载 AssetManager 会让 WebView 找不到自己的资源包。
        // 顺序必须在 super.onCreate() 之前，node 运行时/本机服务初始化要读插件 assets。
        runCatching { android.webkit.WebSettings.getDefaultUserAgent(this) }
            .onSuccess { Log.i("WebViewBoot", "provider ready") }
            .onFailure { Log.e("WebViewBoot", "provider init failed", it) }
        com.github.tvbox.osc.mobile.bootstrap.CapabilityBootstrap.mountAssets(this)
        super.onCreate()
    }

    private val appScope by lazy { CoroutineScope(SupervisorJob() + Dispatchers.IO) }
    private val mainHandler by lazy { Handler(Looper.getMainLooper()) }

    override fun onClientCreate() {
        org.greenrobot.eventbus.EventBus.getDefault().register(this)
        // 本地配置包（clan://）、直播 py 爬虫和 do=py 播放地址都依赖 9978 这个本机服务
        runCatching { ControlManager.get().startServer() }
        // 调试包打开 WebView DevTools（chrome://inspect / adb forward）
        if (BuildConfig.DEBUG) {
            runCatching { WebView.setWebContentsDebuggingEnabled(true) }
        }
        // 用 Ktor 引擎：Coil 的 okhttp 集成要 4.x，core 的 OkGo 要 3.x，同包名冲突
        SingletonImageLoader.setSafe { context ->
            ImageLoader.Builder(context)
                // 目录沿用 Coil 默认的 coil3_disk_cache，旧图不丢；上限由「存储与缓存」页设置（默认 512MB，重启生效）。
                // MobileApp 属于本体，不能引用界面插件里的 CachePrefs，按同一个键名读。
                .diskCache {
                    val mb = runCatching { Hawk.get("kp_cache_image_mb", 512) }.getOrNull() ?: 512
                    coil3.disk.DiskCache.Builder()
                        .directory(java.io.File(context.cacheDir, "coil3_disk_cache").absolutePath.toPath())
                        .maxSizeBytes(mb.coerceIn(64, 4096) * 1024L * 1024L)
                        .build()
                }
                .components {
                    // 封面是 base64 / data URI 的站源先解码成字节，见 Base64ImageInterceptor
                    add(Base64ImageInterceptor)
                    // 带时间戳/签名的海报地址按去掉这些参数后的地址做缓存键，见 StableImageKeys
                    add(StableImageKeys)
                    add(KtorNetworkFetcherFactory(httpClient = { HttpClient(Android) }))
                    // assets 里的 SVG（TMDB logo）直接按原文件渲染
                    add(coil3.svg.SvgDecoder.Factory())
                    // Android 9+ 的 GIF / 动图 WebP 用系统解码器。不能先注册 GifDecoder：
                    // 它会抢先接管 GIF，MovieDrawable 在极小绘制边界下可能创建出 0 尺寸位图。
                    if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.P) {
                        add(coil3.gif.AnimatedImageDecoder.Factory())
                    } else {
                        add(coil3.gif.GifDecoder.Factory())
                    }
                }
                .build()
        }
        com.github.tvbox.osc.mobile.bootstrap.WebDavBackupJobService.reschedule(this)
    }

    override fun onPreferencesReady() {
        // 清掉旧版「豆瓣剧评服务地址」配置：剧评已改为本机直连豆瓣
        com.github.tvbox.osc.mobile.extension.purgeLegacyExtensionPreferences()
        // 点播/直播默认 SurfaceView 渲染，可在「设置 → 播放设置」改成 TextureView
        // （短剧自己指定 TextureView，不受影响）
        if (!Hawk.contains(HawkConfig.PLAY_RENDER)) Hawk.put(HawkConfig.PLAY_RENDER, 1)
        // Overlap Node preparation with the rest of Application initialization.
        // 插件加载失败只当作没有这个能力，不能连累整个启动流程。
        runCatching {
            if (com.github.tvbox.osc.mobile.bootstrap.CapabilityBootstrap.hasCapability("node")) setupNodeSpiderBridge()
        }.onFailure { error ->
            if (error is VirtualMachineError && error !is InternalError) throw error
            Log.e("MobileApp", "node bridge unavailable", error)
        }
    }

    /**
     * NodeJS 爬虫源接入：api 为 /spider/{key}/{type} 相对路径的
     * 站点由 core getCSP 路由到 NodeSpider。
     */
    private fun setupNodeSpiderBridge() {
        ApiConfig.get().setNodeSpiderFactory { sourceBean ->
            NodeSpiderRegistry.spiderFor(sourceBean)
        }
        NodeJsSpiderService.onToast = { text ->
            mainHandler.post { Toast.makeText(this, text, Toast.LENGTH_SHORT).show() }
        }
        NodeJsSpiderService.onOpenWebview = { url ->
            NodeUiEvents.emitWebview(url)
        }
        NodeJsSpiderService.onDanmuPush = { url ->
            NodeUiEvents.emitDanmu(url)
        }
        // 上次用的 node 接口：只预热运行时，站点由首页/接口页拉取后合并。
        val active = NodeJsApiStore.activeUrl()
        if (active.isNotEmpty()) {
            NodeJsApiStore.setActive(active)
            appScope.launch { runCatching { NodeJsSpiderService.warmup(this@MobileApp) } }
        } else {
            NodeJsApiStore.clearActive()
        }
    }
}
