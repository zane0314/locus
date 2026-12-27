package com.zane.zanebox.runtime

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.BroadcastReceiver
import android.content.IntentFilter
import android.net.VpnService
import android.os.Build
import android.os.IBinder
import android.os.RemoteCallbackList
import android.os.SystemClock
import android.util.AtomicFile
import androidx.core.app.NotificationCompat
import com.zane.zanebox.MainActivity
import com.zane.zanebox.config.ConfigBuilder
import com.zane.zanebox.config.Purpose
import com.zane.zanebox.core.BundledAssetsExtractor
import com.zane.zanebox.core.CoreSlotStore
import com.zane.zanebox.core.ExtraCoreManager
import com.zane.zanebox.core.MultiCoreEngine
import com.zane.zanebox.core.MultiCorePlanner
import com.zane.zanebox.core.NativePlatform
import com.zane.zanebox.core.SingBoxNative
import com.zane.zanebox.core.SubscriptionDns
import com.zane.zanebox.data.AppData
import com.zane.zanebox.data.NodeStatusUpdate
import com.zane.zanebox.data.ZaneStore
import com.zane.zanebox.subscription.SubscriptionScheduler
import com.zane.zanebox.subscription.SubscriptionPlan
import com.zane.zanebox.subscription.SubscriptionUpdater
import com.zane.zanebox.subscription.update
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.URL
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicReference

class ZaneRuntime(private val owner:Service,private val vpn:VpnService?):ContextWrapper(owner) {
    companion object {
        internal const val LEGACY_NOTIFICATION_CHANNEL_ID="proxy"
        internal const val NOTIFICATION_CHANNEL_ID="proxy_v2"
        private const val MAX_WAKELOCK_HOLD_MS=12L*60L*60L*1000L
        private const val MIN_RATE_NOTIFICATION_INTERVAL_MS=1000L
        private const val MIN_SUBSCRIPTION_ALARM_DELAY_MS=60_000L
        private val TOKEN_UUID_REGEX=Regex("[0-9a-f-]{36}")
        private val VALIDATE_FILE_REGEX=Regex("validate-[0-9a-f-]{36}\\.json")
        private val CONNECTION_ID_REGEX=Regex("[a-zA-Z0-9-]{1,128}")
        private val SAFE_ERROR_REGEX=Regex("(?i)(password|secret|uuid|token)([\"'\\s:=]+)[^,}\\s]+")
        private val SECRET_HEX_REGEX=Regex("[0-9a-f]{64}")
        private val SPLIT_WS_REGEX=Regex("[\\s,;]+")
        private val ASSET_FILE_REGEX=Regex("asset-[0-9a-f-]{36}-(geoip|geosite)\\.db")
        private val RESTORE_FILE_REGEX=Regex("restore-[0-9a-f-]{36}\\.json")
        private val TEST_REQUEST_REGEX=Regex("[0-9a-f-]{36}(:[1-9][0-9]{0,18})?")
        private val IP_LITERAL_REGEX=Regex("[0-9a-fA-F.:]+")
        internal fun ensureNotificationChannel(manager:NotificationManager) {
            if(Build.VERSION.SDK_INT<26)return
            manager.deleteNotificationChannel(LEGACY_NOTIFICATION_CHANNEL_ID)
            val channel=NotificationChannel(NOTIFICATION_CHANNEL_ID,"Locus 代理",NotificationManager.IMPORTANCE_LOW).apply {
                setShowBadge(false)
            }
            manager.createNotificationChannel(channel)
        }
    }
    private val resources=RuntimeResources()
    private val scope=resources.scope
    private val access=Mutex()
    private val subscriptionApply=Mutex()
    private val commands=Channel<Pair<RuntimeCommand,String>>(Channel.UNLIMITED)
    private val current=AtomicReference(RuntimeSnapshot())
    private val callbacks=RemoteCallbackList<IRuntimeCallback>()
    private lateinit var store:ZaneStore
    private lateinit var platform:NativePlatform
    private lateinit var engine:MultiCoreEngine
    @Volatile private var platformReady=false
    private fun extractBundledGeoAsset(kind:String,dst:File) {
        val tmpXz=File(dst.parentFile,".$kind.bundled.xz.tmp")
        try {
            assets.open("sing-box/$kind.db.xz").use { input ->
                tmpXz.outputStream().use { output ->
                    input.copyTo(output,65536)
                    output.fd.sync()
                }
            }
            com.zane.zanebox.core.RustCore.unxz(tmpXz.absolutePath,dst.absolutePath,64L*1024L*1024L)
        } finally { tmpXz.delete() }
    }
    private fun ensurePlatformInitialized(
        reconnectOnProbeRollback: Boolean = current.get().connectionState in setOf(
            RuntimeState.CONNECTED,
            RuntimeState.STARTING,
        ),
    ) {
        if(!platformReady) {
            val assetsDir=File(filesDir,"core-assets")
            if(assetsDir.isDirectory) {
                listOf("geoip","geosite").forEach { kind ->
                    val health=com.zane.zanebox.config.recoverOrFallbackAssetOnStartup(
                        assetsDir=assetsDir,
                        kind=kind,
                        extractBundled={ dst -> extractBundledGeoAsset(kind,dst) },
                    )
                    when(health) {
                        com.zane.zanebox.config.StartupAssetHealth.OK -> Unit
                        com.zane.zanebox.config.StartupAssetHealth.RECOVERED ->
                            android.util.Log.w("LinksAssets","startup asset rollback recovery kind=$kind result=$health")
                        com.zane.zanebox.config.StartupAssetHealth.CLEANUP_ONLY_FAILED -> {
                            android.util.Log.w("LinksAssets","startup asset rollback cleanup failed (active db valid) kind=$kind")
                            event("message","$kind 旧回滚备份清理失败，当前数据库校验完好")
                        }
                        com.zane.zanebox.config.StartupAssetHealth.RESTORED_BUNDLED -> {
                            android.util.Log.w("LinksAssets","startup asset corrupt/unverified; quarantined and restored bundled fallback kind=$kind")
                            event("message","$kind 资源文件损坏，已隔离并恢复内置保底库")
                        }
                        com.zane.zanebox.config.StartupAssetHealth.UNRECOVERABLE ->
                            throw IllegalStateException("$kind 资源文件损坏且内置保底库恢复失败，已阻止初始化内核")
                    }
                }
            }
            BundledAssetsExtractor.ensureExtracted(this)
            platform.initialize()
            try {
                SingBoxNative.verifyPendingSlotHealth(this) {
                    val minimalConfig = JSONObject()
                        .put("outbounds", JSONArray().put(JSONObject().put("type", "direct").put("tag", "direct")))
                        .put("route", JSONObject().put("final", "direct"))
                        .toString()
                    engine.validate(minimalConfig)
                }
            } catch (e: SingBoxNative.HealthProbeFailedException) {
                runCatching { platform.close() }
                event("message", e.message ?: "sing-box 新内核健康探针失败，正在重启后台进程自动回滚")
                event(
                    "bgRestarting",
                    JSONObject()
                        .put("wasConnected", reconnectOnProbeRollback)
                        .put("probeRollback", true)
                        .toString(),
                )
                android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
                    android.os.Process.killProcess(android.os.Process.myPid())
                }, 120L)
                throw e
            }
            platformReady=true
        }
    }
    @Volatile private var appliedData:AppData?=null
    private var appliedConfig:String?=null
    @Volatile private var clashApiActive=false
    private var cachedChainPlansConfig:String?=null
    private var cachedChainPlans:List<ChainProbePlan> = emptyList()
    private var cachedWgConfig:String?=null
    private var cachedWgSelectionEpoch:Long=-1L
    private var cachedActiveWireGuard:Boolean=false
    private fun cachedChainProbePlans(config:String?):List<ChainProbePlan> {
        if(config.isNullOrBlank())return emptyList()
        if(config===cachedChainPlansConfig || config==cachedChainPlansConfig)return cachedChainPlans
        return ChainProbePlan.read(config).also {
            cachedChainPlansConfig=config
            cachedChainPlans=it
        }
    }
    private fun cachedHasActiveWireGuard():Boolean {
        val cfg=appliedConfig
        val ep=selectionEpoch.get()
        if(cfg===cachedWgConfig && ep==cachedWgSelectionEpoch)return cachedActiveWireGuard
        return SamplingPolicy.hasActiveWireGuard(cfg,latestSelections).also {
            cachedWgConfig=cfg
            cachedWgSelectionEpoch=ep
            cachedActiveWireGuard=it
        }
    }
    private val power by lazy {getSystemService(android.os.PowerManager::class.java)}
    private var idle=false
    @Volatile private var subscriptionBusy=false
    private var subscriptionApplying=false
    private var ruleScheduleSignature=""
    private val ready=CompletableDeferred<Unit>()
    private val visibleClients=ConcurrentHashMap<String,Long>()
    private val samplerWake=Channel<Unit>(Channel.CONFLATED)
    private val chainTestsWake=Channel<Unit>(Channel.CONFLATED)
    private var sampler:Job?=null
    private var chainTests:Job?=null
    @Volatile private var latestSelections:JSONObject=JSONObject()
    private val selectionEpoch=java.util.concurrent.atomic.AtomicLong()
    private class FixedRoundSupersededException : Exception("fixed smart node test superseded")
    private class FixedNodeSchedule(val wake:Channel<Unit> = Channel(Channel.CONFLATED)) {
        @Volatile var deferred:Boolean=false
        var job:Job?=null
    }
    private val fixedNodeLock=Any()
    @Volatile private var activeFixedSchedule:FixedNodeSchedule?=null
    @Volatile private var lastFixedNodeTestMs=0L
    @Volatile private var chainSelectionState="{}"
    @Volatile private var tests:Job?=null
    @Volatile private var activeTestPauseOnScreenOff=false
    @Volatile private var manualTestReserved=false
    private var manualTestReserveToken=0L
    private val testAccess=Mutex()
    private val testStateLock=Any()
    private val testEpoch=java.util.UUID.randomUUID().toString()
    private var testSequence=0L
    private var activeTestBatch=0L
    private var testState=JSONObject().put("epoch",testEpoch).put("batchId",0).put("request","").put("nodes",JSONArray()).put("total",0).put("completed",0).put("running",false).toString()
    @Volatile private var speedHandle:Long=0L
    private var speedJob:Job?=null
    private var ruleUpdates:Job?=null
    private var subscriptionUpdates:Job?=null
    @Volatile private var destroyed=false
    private var ownsSubscriptionAlarm=false
    private var armedSubscriptionAlarmAt=-1L
    private var ownsAutoTestAlarm=false
    private var inexactAlarmWarned=false
    @Volatile private var activeUrlTestGroups:Set<String> = emptySet()
    @Volatile private var managedUrlTestGroups:Set<String> = emptySet()
    private val lastLoggedRoundSeq=ConcurrentHashMap<String,Long>()
    private var autoTestJob:Job?=null
    @Volatile private var deferredNetworkRefresh=false
    private val deferredSubscriptionTestGroups=LinkedHashSet<Long>()
    private val networkRefresh=NetworkRefreshCoordinator(scope,lock=testStateLock) { epoch -> refreshSmartLatencyOnNetworkChange(epoch) }
    private val subscriptionAlarm by lazy { PendingIntent.getBroadcast(this,2,Intent("$packageName.SUBSCRIPTION_UPDATE").setPackage(packageName).addFlags(Intent.FLAG_RECEIVER_FOREGROUND),PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE) }
    private val autoTestAlarm by lazy { PendingIntent.getBroadcast(this,3,Intent("$packageName.AUTO_TEST").setPackage(packageName).addFlags(Intent.FLAG_RECEIVER_FOREGROUND),PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE) }
    private var stunJob:Job?=null
    private val stunAccess=Mutex()
    @Volatile private var stunVersion=0L
    private var sessionTx=0L
    private var sessionRx=0L
    private var lastProxySelection=""
    @Volatile private var lastAutoNode=0L
    @Volatile private var cachedSecret:String?=null
    @Volatile private var apiPort=9090
    private var publishedFlags=""
    private val notificationLock=Any()
    private val notificationEpoch=java.util.concurrent.atomic.AtomicLong()
    private val notificationIconReads=java.util.concurrent.atomic.AtomicLong()
    private var publishedIconRead=0L
    private var publishedIcon=skinNotificationIcon(com.zane.zanebox.data.SettingDefaults.value("uiSkin"))
    private var notificationText=""
    private var notificationTitle=""
    private var notificationBody=""
    private var lastRateNotificationMs=0L
    private var inForeground=false
    private var channelReady=false
    private var wakeLock:android.os.PowerManager.WakeLock?=null
    private val wakeReceiver=object:BroadcastReceiver() {
        override fun onReceive(context:Context,intent:Intent) {
            if(intent.action==Intent.ACTION_SCREEN_ON && current.get().connectionState==RuntimeState.CONNECTED) {
                samplerWake.trySend(Unit)
                dispatch("wakeReset","")
                afterReady {
                    access.withLock {syncIdle()}
                    onScreenOnAutoTest()
                }
            }
            if(intent.action==Intent.ACTION_SCREEN_OFF) {
                cancelAutoTestAlarm()
                cancelPauseableAutoTestIfScreenOff()
                afterReady {access.withLock {syncIdle()}}
            }
            if(intent.action=="$packageName.AUTO_TEST")onAutoTestAlarm()
            if(intent.action=="$packageName.SUBSCRIPTION_UPDATE")afterReady {checkSubscriptionUpdates()}
            if(intent.action==android.os.PowerManager.ACTION_DEVICE_IDLE_MODE_CHANGED)afterReady {
                access.withLock {syncIdle()}
                if(SamplingPolicy.allowBackgroundAutoTest(power.isInteractive,power.isDeviceIdleMode)) {
                    onScreenOnAutoTest()
                } else {
                    cancelAutoTestAlarm()
                    cancelPauseableAutoTestIfScreenOff()
                }
            }
        }
    }
    private val traffic=RuntimeTraffic({store.snapshot()}) {store.putSetting("trafficData",it)}
    private val connectionBytes get()=traffic.connectionBytes
    private val counters get()=traffic.counters
    private val binder=object:IRuntime.Stub() {
        override fun getSnapshot()=current.get().json()
        override fun registerCallback(callback:IRuntimeCallback) {
            callbacks.register(callback)
            runCatching {
                callback.onSnapshot(current.get().json())
                callback.onEvent("autoSelection",lastAutoNode.toString())
                callback.onEvent("chainSelections",chainSelectionState)
                synchronized(testStateLock){callback.onEvent("testing",JSONObject(testState).put("begin",true).toString())}
            }.onFailure { callbacks.unregister(callback) }
        }
        override fun unregisterCallback(callback:IRuntimeCallback) { callbacks.unregister(callback) }
        override fun command(action:String,payload:String) { dispatch(action,payload) }
    }
    fun create() {
        store=ZaneStore(this,autoLoad=false)
        platform=NativePlatform(applicationContext,vpn) { selector,tag ->
            if(selector.startsWith("merge-")) {
                val id=selector.removePrefix("merge-").toLongOrNull();val node=tag.removePrefix("node-").toLongOrNull()
                if(id!=null && node!=null) scope.launch { runCatching { store.update { d -> d.copy(merges=d.merges.map { if(it.id==id) it.copy(selectedId=node) else it }) };event("message","分流组选择已更新") } }
            }
        }.apply {
            onNetworkChanged={ signature,validated ->
                if(!destroyed && current.get().connectionState==RuntimeState.CONNECTED) {
                    networkRefresh.onNetworkChanged(signature,validated)
                } else {
                    networkRefresh.cancel()
                }
            }
        }
        engine=MultiCoreEngine(this,platform,vpn?.let { service -> { fd -> service.protect(fd) } },onExtraCoreLost={
            afterReady {
                access.withLock {
                    if(current.get().connectionState==RuntimeState.CONNECTED) {
                        stopCore()
                        event("message","附加内核服务中断，连接已关闭")
                    }
                }
            }
        })
        androidx.core.content.ContextCompat.registerReceiver(this,wakeReceiver,IntentFilter(Intent.ACTION_SCREEN_ON).apply{addAction(Intent.ACTION_SCREEN_OFF);addAction("$packageName.SUBSCRIPTION_UPDATE");addAction("$packageName.AUTO_TEST");addAction(android.os.PowerManager.ACTION_DEVICE_IDLE_MODE_CHANGED)},androidx.core.content.ContextCompat.RECEIVER_NOT_EXPORTED)
        val initialization=resources.initialize {
            access.withLock {
                currentCoroutineContext().ensureActive()
                if(store.readSetting(com.zane.zanebox.data.SettingDefaults.MTU_MIGRATION_KEY)!=com.zane.zanebox.data.SettingDefaults.MTU_MIGRATION_VERSION) {
                    store.update { com.zane.zanebox.data.SettingDefaults.withMigratedMtuDefault(it) }
                }
                currentCoroutineContext().ensureActive()
                val saved=store.readSetting("trafficData")
                if(saved.isNotBlank())runCatching {val data=JSONObject(saved);listOf("apps","domains","nodes").forEach {counters.put(it,data.optJSONObject(it) ?: JSONObject())}}
                ready.complete(Unit)
            }
        }
        scope.launch {
            try {
                initialization.await()
                refreshNotificationIcon()
                for((action,payload) in commands)execute(action,payload)
            } catch(e:CancellationException) {ready.cancel(e);throw e}
            catch(e:Exception) {ready.completeExceptionally(e);try {failed(e);event("message",safeError(e))} finally {owner.stopSelf()}}
        }
    }
    fun bind():IBinder = binder
    fun startCommand(intent:Intent?):Int {
        val stopping=intent?.action=="stop"
        // Every FGS entry owes startForeground, including STOP on a cold or already-bound service.
        // This path must never wait for SQLite or native initialization.
        try {
            foregroundEntry(if(stopping)"正在断开" else if(current.get().connectionState==RuntimeState.CONNECTED)"已连接" else "正在连接")
        } catch(e:SecurityException) {
            failed(e);event("message",safeError(e));owner.stopSelf()
            return Service.START_NOT_STICKY
        }
        if(intent?.action=="foreground")intent.getStringExtra("request")?.let {event("foregroundReady",it)}
        if(stopping)dispatch("stop","")
        else {
            dispatch("refreshNotification","")
            if(intent?.action!="foreground")dispatch("start","")
        }
        return Service.START_STICKY
    }
    private fun afterReady(action:suspend ()->Unit)=scope.launch {withRuntimeReady(ready,action)}
    private fun dispatch(action:String,payload:String) {
        if(destroyed)return
        if(action=="stop")notificationEpoch.incrementAndGet()
        if(action=="refreshNotification") {
            afterReady {runCatching {refreshNotificationIcon()}.onFailure {event("message","通知图标刷新失败")}}
            return
        }
        if(action=="uiVisible") {
            val (token,value)=payload.split('|',limit=2).takeIf{it.size==2} ?: return
            if(!token.matches(TOKEN_UUID_REGEX))return
            val now=SystemClock.elapsedRealtime()
            visibleClients.entries.removeIf { now-it.value>=15000L }
            if(value=="true") {
                val wasEmpty=visibleClients.isEmpty()
                visibleClients[token]=now
                if(wasEmpty && current.get().connectionState==RuntimeState.CONNECTED)samplerWake.trySend(Unit)
            } else visibleClients.remove(token)
            return
        }
        if(action in setOf("ip","validate","logs","systemLogs","connections","panel","resolveSubscriptionDns","queryCoreInfo"))afterReady {RuntimeCommand.fromWire(action)?.let {execute(it,payload)}}
        else RuntimeCommand.fromWire(action)?.let {commands.trySend(it to payload)}
    }
    private suspend fun execute(action:RuntimeCommand,payload:String) {
            val began=SystemClock.elapsedRealtime()
            try { when(action) {
                RuntimeCommand.START -> access.withLock { if(current.get().connectionState !in listOf(RuntimeState.STARTING,RuntimeState.CONNECTED,RuntimeState.STOPPING)) startCore() }
                RuntimeCommand.STOP -> access.withLock { stopCore() }
                RuntimeCommand.RELOAD,RuntimeCommand.AUTO_RELOAD -> access.withLock {reloadCore(action==RuntimeCommand.AUTO_RELOAD)}
                RuntimeCommand.SUBSCRIPTION_UPDATED -> applySubscription(payload)
                RuntimeCommand.LIVE_SETTINGS -> access.withLock {applyLiveSettings(store.snapshot());if(current.get().connectionState==RuntimeState.CONNECTED)startRuleUpdates()}
                RuntimeCommand.SELECT -> {
                    val request=parseSelectRequest(payload);var changed=false
                    // Success, no-op and failure all report back, so the client can always release the token.
                    try { changed=access.withLock { selectNode(request.id) } }
                    finally { if(request.token.isNotBlank())event("selected",JSONObject().put("id",request.id).put("token",request.token).put("changed",changed).put("autoTest",store.snapshot().bool("autoTestSelectedNode")).toString()) }
                }
                RuntimeCommand.SELECT_AUTO -> access.withLock {
                    val before=store.snapshot()
                    check(current.get().connectionState !in listOf(RuntimeState.STARTING,RuntimeState.STOPPING)) { "请等待连接操作完成" }
                    val previous=appliedData
                    val base=if(current.get().connectionState==RuntimeState.CONNECTED)previous ?: before else before
                    val next=base.copy(settings=base.settings+("homeAutoSelect" to "true"))
                    val (effectiveNext,config)=prepareRuntimeConfig(next);ensurePlatformInitialized();engine.validate(config)
                    if(!before.bool("homeAutoSelect")) {
                        val running=current.get().connectionState==RuntimeState.CONNECTED
                        store.update { it.copy(settings=it.settings+("homeAutoSelect" to "true")) }
                        try { if(running) { stopCore(terminal=false,syncSelection=false);startCore(next,config,effectiveNext) };event("message","已启用自动选择") }
                        catch(e:Exception) { store.update { it.copy(settings=it.settings+("homeAutoSelect" to before.setting("homeAutoSelect","false"))) };if(running)runCatching{startCore(previous)};throw e }
                    }
                }
                RuntimeCommand.RESTORE -> access.withLock { restoreData(payload) }
                RuntimeCommand.VALIDATE -> { val args=JSONObject(payload);val name=args.getString("name");val filename=args.getString("file");require(filename.matches(VALIDATE_FILE_REGEX));val file=File(noBackupFilesDir,filename);val error=try { require(file.length() in 1..64*1024*1024L);ensurePlatformInitialized();engine.validate(file.readText());"" } catch(e:Exception) { safeError(e) } finally { file.delete() };event("validation",JSONObject().put("name",name).put("error",error).toString()) }
                RuntimeCommand.TEST -> { val args=JSONObject(payload);startTests(args.getJSONArray("ids"),args.getString("request"),quiet=args.optBoolean("quiet")) }
                RuntimeCommand.CANCEL_TESTS -> { cancelTestBatch();event("message","测速已取消") }
                RuntimeCommand.LOGS -> { val log=File(cacheDir,"neko.log");event("logs",JSONArray(LogTail.read(log)).toString()) }
                RuntimeCommand.CLEAR_LOGS -> { File(cacheDir,"neko.log").writeText("");event("logs","[]") }
                RuntimeCommand.SYSTEM_LOGS -> { val process=ProcessBuilder("logcat","-d","-t","500").redirectErrorStream(true).start();val lines=process.inputStream.bufferedReader().use { it.readLines().takeLast(500) };process.waitFor();event("logs",JSONArray(lines).toString()) }
                RuntimeCommand.WAKE_RESET -> access.withLock { if(current.get().connectionState==RuntimeState.CONNECTED && store.snapshot().bool("wakeResetConnections")) {SingBoxNative.resetAllConnections(true);android.util.Log.i("LinksRuntime","wakeReset applied=true thread=${Thread.currentThread().name}")} }
                RuntimeCommand.ASSET -> access.withLock { installAsset(payload) }
                RuntimeCommand.IP -> queryIp()
                RuntimeCommand.TRAFFIC -> event("traffic",traffic.trafficJson())
                RuntimeCommand.RESET_TRAFFIC -> { synchronized(counters) { listOf("apps","domains","nodes").forEach { counters.put(it,JSONObject()) } };traffic.persistTraffic();event("traffic",traffic.trafficJson());event("message","累计统计已清空") }
                RuntimeCommand.STATS -> { store.update { it.copy(settings=it.settings+("statsEnabled" to payload.toBoolean().toString())) };event("message","统计状态已保存") }
                RuntimeCommand.CONNECTIONS -> event("connections",api("/connections"))
                RuntimeCommand.PANEL -> { check(current.get().connectionState==RuntimeState.CONNECTED) { "请先连接代理" };check(store.snapshot().bool("clashApi") || store.snapshot().bool("statsEnabled")) { "请先启用 Clash API 或流量统计" };api("/version");val port=apiPort;event("panel","http://127.0.0.1:$port/ui/#/?hostname=http%3A%2F%2F127.0.0.1%3A$port&secret=${ownerSecret()}") }
                RuntimeCommand.CLOSE_CONNECTION -> { require(payload.matches(CONNECTION_ID_REGEX));api("/connections/$payload","DELETE");event("connections",api("/connections")) }
                RuntimeCommand.CLOSE_ALL_CONNECTIONS -> { api("/connections","DELETE");event("connections",api("/connections")) }
                RuntimeCommand.SPEED -> startSpeed(JSONObject(payload))
                RuntimeCommand.CANCEL_SPEED -> { speedHandle.takeIf { it!=0L }?.let { runCatching { SingBoxNative.speedTestCancel(it) } };speedJob?.cancel();event("speed",JSONObject().put("stage","cancelled").put("done",true).put("error","速度测试已取消").toString());event("message","速度测试已取消") }
                RuntimeCommand.STUN -> startStun(payload)
                RuntimeCommand.CANCEL_STUN -> { stunVersion++;stunJob?.cancel();event("stun",JSONObject().put("running",false).put("error","已取消").toString()) }
                RuntimeCommand.TARGET_TEST -> { val args=JSONObject(payload);startTests(JSONArray(),args.getString("request"),TargetRequest(args.getString("target"),args.optString("serviceKey"))) }
                RuntimeCommand.RESOLVE_SUBSCRIPTION_DNS -> {
                    val args=JSONObject(payload)
                    val reqId=args.getString("request")
                    val host=args.getString("host")
                    val resolver=args.getString("resolver")
                    val out=JSONObject().put("request",reqId)
                    try {
                        val ips=SubscriptionDns.lookupInBgProcess(applicationContext,host,resolver,store.snapshot())
                        out.put("addresses",JSONArray(ips))
                    } catch(e:Exception) {
                        out.put("error",safeError(e))
                    }
                    event("subDnsResult",out.toString())
                }
                RuntimeCommand.QUERY_CORE_INFO -> {
                    val info=SingBoxNative.ensureLoaded(this)
                    event("coreInfo",JSONObject()
                        .put("version",info.version)
                        .put("source",info.source.name)
                        .put("slot",info.slot ?: "")
                        .put("abiVersion",info.abiVersion)
                        .put("pid",android.os.Process.myPid())
                        .put("lastRollbackReason","")
                        .toString())
                }
                RuntimeCommand.RESTART_BG_PROCESS -> access.withLock {
                    val wasConnected=current.get().connectionState==RuntimeState.CONNECTED
                    if(wasConnected) stopCore(terminal=false,syncSelection=true)
                    event("bgRestarting",JSONObject().put("wasConnected",wasConnected).toString())
                    android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
                        android.os.Process.killProcess(android.os.Process.myPid())
                    }, 120L)
                }
                RuntimeCommand.RECYCLE_EXTRA_CORES -> access.withLock {
                    val args=runCatching { JSONObject(payload) }.getOrElse { JSONObject() }
                    val reqId=args.optString("request")
                    val kind=args.optString("kind").lowercase(java.util.Locale.ROOT)
                    if(!com.zane.zanebox.core.CoreFeatureFlags.MULTI_CORE_UI_ENABLED) {
                        event("extraCoreRecycled",JSONObject().put("request",reqId).put("kind",kind).put("version","").put("error","外核功能已隐藏").toString())
                        return@withLock
                    }
                    val expectedVersion=args.optString("expectedVersion").trim()
                    val requireInstalled=args.optBoolean("requireInstalled", true)
                    val out=JSONObject().put("request",reqId).put("kind",kind).put("version","").put("error","")
                    try {
                        tests?.let { cancelTestBatch(it) }
                        val wasConnected=current.get().connectionState==RuntimeState.CONNECTED
                        if(wasConnected) {
                            stopCore(terminal=false,syncSelection=true)
                        }
                        engine.recycleExtraCores()
                        com.zane.zanebox.core.CoreUpdateManager.recycleExtraCoreProcesses(this)

                        // Probe candidate in isolated :extraTest BEFORE reconnecting :extraMain so a
                        // mismatched pending slot is rejected without ever entering activeSlot or :extraMain.
                        var probeError: String? = null
                        if(kind.isNotEmpty() && requireInstalled) {
                            if(!ExtraCoreManager(this, autoRefresh = false).isInstalled(kind)) {
                                probeError="${com.zane.zanebox.core.ExtraCoreNative.displayName(kind)} 未安装"
                            } else {
                                val loadedVer=engine.probeExtraCoreVersion(kind).trim()
                                if(loadedVer.isBlank()) {
                                    val reason=CoreSlotStore(ExtraCoreManager.coresDir(this)).readState(kind).lastRollbackReason
                                    probeError=reason.ifBlank { "${com.zane.zanebox.core.ExtraCoreNative.displayName(kind)} 新进程加载失败（版本探针为空）" }
                                } else if(expectedVersion.isNotEmpty() && !com.zane.zanebox.core.CoreUpdateManager.matchesLoadedVersion(expectedVersion, loadedVer)) {
                                    probeError="${com.zane.zanebox.core.ExtraCoreNative.displayName(kind)} 版本不匹配：期望 $expectedVersion，实际加载 $loadedVer"
                                } else {
                                    out.put("version",loadedVer)
                                }
                            }
                        }

                        if(wasConnected) {
                            startCore(store.snapshot())
                            if(current.get().connectionState!=RuntimeState.CONNECTED && probeError==null) {
                                probeError="外核更新后代理连接未能恢复"
                            }
                        }

                        if(probeError!=null) {
                            throw IllegalStateException(probeError)
                        }
                    } catch(e:Exception) {
                        out.put("error",safeError(e))
                    }
                    event("extraCoreRecycled",out.toString())
                }
            } } catch(e:TimeoutCancellationException) { event("message","操作超时，请重试");if(action==RuntimeCommand.START)owner.stopSelf() }
            catch(e:CancellationException) { throw e }
            catch(e:Exception) { event("message",safeError(e));if(action==RuntimeCommand.STUN)event("stun",JSONObject().put("running",false).put("error",safeError(e)).toString());if(action==RuntimeCommand.START) { failed(e);owner.stopSelf() } }
            finally {android.util.Log.d("LinksRuntime","command=${action.wire} elapsedMs=${SystemClock.elapsedRealtime()-began}")}
    }
    private fun safeError(e:Throwable):String = (e.message ?: e.javaClass.simpleName).replace(SAFE_ERROR_REGEX,"$1$2[隐藏]").take(300)
    private fun event(kind:String,payload:String) = synchronized(callbacks) {
        val n=callbacks.beginBroadcast()
        try { repeat(n) { runCatching { callbacks.getBroadcastItem(it).onEvent(kind,payload) } } } finally { callbacks.finishBroadcast() }
    }
    private fun publish(snapshot:RuntimeSnapshot,data:AppData=store.snapshot()) {
        val value=snapshot.copy(pendingManual=snapshot.connectionState==RuntimeState.CONNECTED && appliedData?.let { com.zane.zanebox.ui.hasManualSettingsPending(it,data) || it.settings["smartPolicyOrder"]!=data.settings["smartPolicyOrder"] }==true)
        current.set(value)
        // Rate samples republish every second; the tile and persisted flags only need connection transitions.
        val flags="${value.connectionState==RuntimeState.CONNECTED}|${vpn==null}"
        val changed=synchronized(this) { (flags!=publishedFlags).also { publishedFlags=flags } }
        if(changed) { getSharedPreferences("runtime",MODE_PRIVATE).edit().putBoolean("connected",value.connectionState==RuntimeState.CONNECTED).putString("serviceMode",if(vpn==null)"proxy" else "vpn").apply();if(Build.VERSION.SDK_INT>=24)android.service.quicksettings.TileService.requestListeningState(this,android.content.ComponentName(this,QuickTileService::class.java)) }
        synchronized(callbacks) { val n=callbacks.beginBroadcast();try { repeat(n) { runCatching { callbacks.getBroadcastItem(it).onSnapshot(value.json()) } } } finally { callbacks.finishBroadcast() } } }
    private fun ownerSecret():String {
        cachedSecret?.let { return it }
        val file=AtomicFile(File(noBackupFilesDir,"clash-api.secret"))
        if(!file.baseFile.exists()) {
            val bytes=ByteArray(32);SecureRandom().nextBytes(bytes)
            val secret=bytes.joinToString("") { "%02x".format(it) }
            val out=file.startWrite()
            try { android.system.Os.fchmod(out.fd,384);out.write(secret.toByteArray());file.finishWrite(out) }
            catch(e:Exception) { file.failWrite(out);throw e }
        }
        return file.openRead().use { it.readBytes().toString(Charsets.US_ASCII) }.also { require(it.matches(SECRET_HEX_REGEX)) { "控制凭证损坏" };cachedSecret=it }
    }
    private fun hasClashController(config:String?):Boolean =
        !config.isNullOrBlank() && runCatching { JSONObject(config).optJSONObject("experimental")?.optJSONObject("clash_api")?.optString("external_controller").orEmpty().isNotBlank() }.getOrDefault(false)

    private fun normalizedSmartRules(data:AppData):AppData =
        com.zane.zanebox.config.withBuiltinSmartRules(data) { assets.open(it).bufferedReader().use { reader->reader.readText() } }

    private fun prepareRuntimeConfig(data:AppData):Pair<AppData,String> {
        val coreNormalized=com.zane.zanebox.core.CoreFeatureFlags.normalizeRuntimeData(data)
        val effective=normalizedSmartRules(coreNormalized)
        val root=JSONObject(ConfigBuilder.build(effective,Purpose.MAIN,runtimeSecret=ownerSecret(),installedPackages=packageManager.getInstalledApplications(0).map{it.packageName}.toSet()))
        root.optJSONObject("experimental")?.optJSONObject("clash_api")?.apply {
            put("external_ui",File(filesDir,"core-assets/yacd").absolutePath)
            put("access_control_allow_origin",JSONArray().put("http://127.0.0.1:${data.setting("apiPort")}"))
            put("access_control_allow_private_network",false)
        }
        return effective to root.toString()
    }
    private fun runtimeConfig(data:AppData):String = prepareRuntimeConfig(data).second
    private fun applyLiveSettings(data:AppData,running:Boolean=current.get().connectionState==RuntimeState.CONNECTED) {
        val signature=data.settings.filterKeys {it.startsWith("smartUrl.") || it in setOf("rulesUpdateInterval","rulesUpdateDelay")}.toString()
        if(running && signature!=ruleScheduleSignature) {ruleScheduleSignature=signature;startRuleUpdates()}
        if(platformReady) SingBoxNative.setNetworkChangeResetConnections(data.bool("networkReset"))
        if(!running || !data.bool("acquireWakeLock"))releaseWakeLock()
        else acquireWakeLock()
    }
    private suspend fun applySubscription(payload:String) {
        val args=JSONObject(payload);val request=args.getString("request");val id=args.getLong("groupId")
        fun completed(error:String="")=event("subscriptionApplied",JSONObject().put("request",request).put("error",error).toString())
        scope.launch {
            var applied=false
            try {subscriptionApply.withLock {
                var ownedTest:Job?=null
                val wakeLockMs=SamplingPolicy.subscriptionApplyWakeLockTimeoutMs(power.isInteractive,power.isDeviceIdleMode)
                val lock=power.newWakeLock(android.os.PowerManager.PARTIAL_WAKE_LOCK,"zanebox:subscription-apply").apply {setReferenceCounted(false);acquire(wakeLockMs)}
                try {
                    access.withLock {subscriptionApplying=true;syncIdle()}
                    applyThenMeasure(7*60000L,
                        apply={access.withLock {check(reloadCore(automatic=true,subscription=true)) {
                            if(current.get().connectionState==RuntimeState.CONNECTED)"订阅已保存，但内核应用失败，原连接已保留"
                            else "订阅已保存，但内核应用失败：${current.get().error.ifBlank { "原连接恢复失败" }}"
                        }}},
                        onApplied={completed();applied=true},
                        measure={
                            if(!SamplingPolicy.shouldMeasureSubscriptionImmediately(power.isInteractive,power.isDeviceIdleMode)) {
                                synchronized(testStateLock) { deferredSubscriptionTestGroups.add(id) }
                                android.util.Log.i("LinksRuntime","deferred subscription measurement while screen off/idle groupId=$id")
                                return@applyThenMeasure
                            }
                            val data=store.snapshot()
                            val ids=data.nodes.filter {it.groupId==id && data.groups.any {g->g.id==id && g.enabled}}.map {it.id}
                            var deferredMidBatch=false
                            ownedTest=startTests(
                                JSONArray(ids),
                                pauseOnScreenOff=true,
                                onScreenOffDeferred={
                                    deferredMidBatch=true
                                    synchronized(testStateLock) { deferredSubscriptionTestGroups.add(id) }
                                },
                            )
                            // The receipt already committed success; measurements remain serialized and cancellable.
                            ownedTest?.join()
                            if(deferredMidBatch) {
                                android.util.Log.i("LinksRuntime","paused subscription measurement mid-batch on screen off/idle groupId=$id")
                            } else if(ownedTest?.isCancelled==true) {
                                event("message","订阅已应用，延迟测试被取消")
                            }
                        },
                        onMeasurementFailure={event("message",if(it is CancellationException)"订阅已应用，延迟测试已取消或超时" else "订阅已应用，延迟测试失败：${safeError(it)}")})
                } finally {
                    try {withContext(NonCancellable) {
                        ownedTest?.takeIf {it.isActive}?.let {cancelTestBatch(it)}
                        access.withLock {subscriptionApplying=false;syncIdle()}
                    }} finally {if(lock.isHeld)lock.release()}
                }
            }} catch(e:TimeoutCancellationException) {if(!applied)completed("订阅自动应用超时，将自动重试")}
            catch(e:CancellationException) {throw e} catch(e:Exception) {if(!applied)completed(safeError(e)) else event("message","订阅已应用，延迟测试收尾失败：${safeError(e)}")}
            finally {if(applied)event("subscriptionMeasured",JSONObject().put("request",request).toString())}
        }
    }
    private suspend fun reloadCore(automatic:Boolean,subscription:Boolean=false):Boolean {
        if(current.get().connectionState!=RuntimeState.CONNECTED){event("message","设置已保存，下次连接时应用");return true}
        val previous=appliedData ?: error("运行配置不可用")
        val saved=store.snapshot()
        val incoming=if(subscription)com.zane.zanebox.ui.preserveManualSettings(previous,saved) else saved
        if(automatic && !subscription && com.zane.zanebox.ui.hasManualSettingsPending(previous,incoming)) {
            event("message","存在需要手动应用的设置，请手动应用修改使配置生效");return false
        }
        val (effectiveNext,next)=try {prepareRuntimeConfig(incoming).also{engine.validate(it.second)}} catch(e:Exception) {
            val detail=safeError(e)
            publish(current.get().copy(error=detail),incoming)
            event("message","配置校验失败，已保留原连接：$detail；请应用修改后重试");return false
        }
        if(automatic && next==appliedConfig) {
            applyLiveSettings(incoming);appliedData=incoming
            if(current.get().error.isNotBlank())publish(current.get().copy(error=""),incoming)
            armAutoTestAlarm()
            startFixedSmartNodeTests(current.get().generation,incoming)
            event("message","设置已应用，无需重启");return true
        }
        try {
            stopCore(terminal=false,syncSelection=false)
            startCore(incoming,next,effectiveNext)
            event("message",if(automatic)"设置已自动应用" else "设置已应用")
        }
        catch(failure:Exception) {
            val detail=safeError(failure)
            try {
                startCore(previous)
                publish(current.get().copy(error="重载失败，已恢复原连接：$detail"),incoming)
                event("message","重载失败，已恢复原连接；保存设置仍待应用修改：$detail")
            } catch(recovery:Exception) {
                val rec=safeError(recovery)
                val combined="重载失败（$detail），恢复原连接也失败（$rec）"
                publish(current.get().copy(error=combined),incoming)
                event("message",combined)
            }
            return false
        }
        return true
    }
    private suspend fun startCore(overrideData:AppData?=null,preparedConfig:String?=null,preparedEffectiveData:AppData?=null) {
        val previous=current.get();publish(RuntimeSnapshot(state=RuntimeState.STARTING.code,generation=previous.generation+1));notification("正在连接")
        try {
            check(vpn==null || VpnService.prepare(this)==null) { "请先授权VPN" }
            ensurePlatformInitialized(reconnectOnProbeRollback = true)
            // InitCore extracts geoip/geosite databases and then YACD asynchronously; YACD's index marks the end.
            // Local geo rule-sets and the panel both need these files, so this only waits on a first run.
            withTimeout(30000) { while(!File(filesDir,"core-assets/yacd/index.html").isFile)delay(50) }
            val data=overrideData ?: store.snapshot()
            val (effectiveData,config)=if(preparedConfig!=null && preparedEffectiveData!=null) preparedEffectiveData to preparedConfig else prepareRuntimeConfig(data)
            platform.metered=data.bool("meteredNetwork")
            val httpProxy=data.bool("appendHttpProxy")
            require(!httpProxy || !data.bool("disableMixedInbound")) { "追加 HTTP 代理需要开启本地 mixed 入口" }
            require(!httpProxy || Build.VERSION.SDK_INT>=29) { "追加 HTTP 代理需要 Android 10 或更新版本" }
            platform.httpProxyPort=if(httpProxy)data.setting("mixedPort").toInt() else 0
            platform.httpProxyBypass=data.setting("httpProxyBypass").split(SPLIT_WS_REGEX).filter { it.isNotBlank() }
            apiPort=data.setting("apiPort").toIntOrNull() ?: 9090
        SingBoxNative.setNetworkChangeResetConnections(data.bool("networkReset"))
            engine.start(config)
            currentCoroutineContext().ensureActive()
            val restoreWarnings=restoreTargetChoices(config)
            applyLiveSettings(data,running=true)
            appliedData=data;appliedConfig=config;clashApiActive=hasClashController(config);selectionEpoch.incrementAndGet();latestSelections=JSONObject();prepareAutoTestState(config);syncIdle()
            lastProxySelection=engine.configuredProxyDefault;lastAutoNode=0;event("autoSelection","0")
            sessionTx=0;sessionRx=0
            val inbounds=JSONObject(config).optJSONArray("inbounds") ?: JSONArray()
            val mixed=(0 until inbounds.length()).map{inbounds.getJSONObject(it)}.firstOrNull{it.optString("type") in listOf("mixed","http")}
            val mixedHost=when(val listen=mixed?.optString("listen","127.0.0.1").orEmpty()){ "","0.0.0.0"->"127.0.0.1";"::"->"::1";else->listen }
            val snapshot=RuntimeSnapshot(state=RuntimeState.CONNECTED.code,started=SystemClock.elapsedRealtime(),generation=current.get().generation,mixedHost=mixedHost,mixedPort=mixed?.optInt("listen_port") ?:0)
            publish(snapshot);notification("已连接")
            startSampler(snapshot.generation)
            startChainTests(snapshot.generation,config,data)
            startFixedSmartNodeTests(snapshot.generation,data)
            armAutoTestAlarm()
            armSubscriptionAlarm()
            startRuleUpdates()
            deferredNetworkRefresh=false
            networkRefresh.reset(platform.currentNetworkSignature())
            val warnings=ConfigBuilder.warnings(effectiveData)+restoreWarnings
            if(warnings.isNotEmpty()) event("message",warnings.joinToString("\n")) else event("message","已连接")
        } catch(e:Exception) { failed(e);throw e }
    }
    private suspend fun installAsset(filename:String) {
        require(filename.matches(ASSET_FILE_REGEX)) { "资源暂存名无效" }
        val stage=File(noBackupFilesDir,filename)
        val kind=filename.substringAfterLast('-').removeSuffix(".db")
        val targetFile=File(filesDir,"core-assets/$kind.db")
        val backupFile=File(filesDir,"core-assets/$kind.db.rollback")
        try {
            check(current.get().connectionState !in listOf(RuntimeState.STARTING,RuntimeState.STOPPING)) { "请等待连接操作完成" }
            ensurePlatformInitialized()
            withTimeout(30000) { while(!File(filesDir,"core-assets/yacd/index.html").isFile)delay(50) }
            require(stage.length() in 16..64*1024*1024L)
            val code=com.zane.zanebox.config.geoAssetCode(kind,stage)
            val asset=AtomicFile(targetFile)
            fun streamCopy(src:File,dst:AtomicFile) {
                val output=dst.startWrite()
                try {
                    src.inputStream().use { input ->
                        val buf=ByteArray(65536)
                        while(true) {
                            val n=input.read(buf)
                            if(n<0) break
                            output.write(buf,0,n)
                        }
                    }
                    dst.finishWrite(output)
                } catch(e:Exception) { dst.failWrite(output);throw e }
            }
            val assetsDir=File(filesDir,"core-assets")
            val preRecovery=com.zane.zanebox.config.recoverPendingAssetRollback(assetsDir,kind)
            if(preRecovery==com.zane.zanebox.config.AssetRecoveryResult.FAILED || backupFile.exists()) {
                throw IllegalStateException("检测到未清理或损坏的回滚备份，已中止本次 $kind 资源安装")
            }
            val hadPrevious=targetFile.isFile
            if(hadPrevious) {
                com.zane.zanebox.config.createAssetRollbackBackup(targetFile,backupFile)
            }
            val restart=current.get().connectionState==RuntimeState.CONNECTED
            val runningData=if(restart)appliedData ?: error("运行配置不可用") else null
            var restartedNewCore=false
            try {
                if(restart)stopCore(terminal=false)
                streamCopy(stage,asset)
                val config=JSONObject().put("outbounds",JSONArray().put(JSONObject().put("type","direct").put("tag","direct")))
                    .put("route",JSONObject().put("final","direct").put("rule_set",JSONArray().put(JSONObject().put("type","local").put("tag","asset-check").put("format","binary").put("path","$kind:$code")))
                        .put("rules",JSONArray().put(JSONObject().put("rule_set",JSONArray().put("asset-check")).put("action","route").put("outbound","direct"))))
                engine.validate(config.toString())
                if(restart) {
                    startCore(runningData)
                    restartedNewCore=true
                }
                com.zane.zanebox.config.writeAssetCommittedChecksum(targetFile)
                if(!com.zane.zanebox.config.deleteAssetRollbackFiles(backupFile)) {
                    android.util.Log.w("LinksAssets","committed $kind asset but failed to remove rollback files")
                }
            } catch(e:Exception) {
                try {
                    if(restartedNewCore) {
                        stopCore(terminal=false)
                        check(current.get().connectionState==RuntimeState.STOPPED) { "回滚前内核未完全停止" }
                    }
                    if(hadPrevious && backupFile.isFile) {
                        val recovered=com.zane.zanebox.config.recoverPendingAssetRollback(assetsDir,kind)
                        check(recovered==com.zane.zanebox.config.AssetRecoveryResult.RESTORED) {
                            "回滚备份校验或原子恢复失败($recovered)"
                        }
                    } else if(!hadPrevious) {
                        asset.delete()
                    }
                    if(restart)startCore(runningData)
                }
                catch(recovery:Exception) {
                    e.addSuppressed(recovery)
                    throw IllegalStateException("资源更新失败，恢复原文件或代理失败：${safeError(recovery)}",e)
                }
                throw IllegalStateException("资源更新失败，已恢复原文件"+(if(restart)"和代理连接" else "")+"：${safeError(e)}",e)
            }
            event("assetInstalled","$kind 已更新并通过内核校验"+(if(restart)"，代理已重启" else "，下次连接时生效"))
        } finally { stage.delete() }
    }
    private fun failed(error:Exception) {
        releaseWakeLock();clashApiActive=false;selectionEpoch.incrementAndGet();latestSelections=JSONObject();idle=false;deferredNetworkRefresh=false
        synchronized(testStateLock) { deferredSubscriptionTestGroups.clear() }
        cancelAutoTestAlarm();autoTestJob?.cancel();autoTestJob=null;cancelFixedSmartNodeTests();deferredNetworkRefresh=false;networkRefresh.cancel()
        sampler?.cancel();chainTests?.cancel();chainSelectionState="{}";event("chainSelections","{}");ruleUpdates?.cancel();runCatching { engine.close() }
        publish(RuntimeSnapshot(state=RuntimeState.FAILED.code,generation=current.get().generation,error=safeError(error)),appliedData ?: store.data.value)
        foregroundStop()
    }
    private fun stopCore(terminal:Boolean=true,syncSelection:Boolean=true) {
        cancelAutoTestAlarm();autoTestJob?.cancel();autoTestJob=null;cancelFixedSmartNodeTests();deferredNetworkRefresh=false;networkRefresh.cancel()
        if(terminal)subscriptionUpdates?.cancel()
        releaseWakeLock()
        if(current.get().connectionState==RuntimeState.STOPPED) { clashApiActive=false;selectionEpoch.incrementAndGet();latestSelections=JSONObject();idle=false;if(terminal) {appliedData=null;appliedConfig=null;activeUrlTestGroups=emptySet();managedUrlTestGroups=emptySet();lastLoggedRoundSeq.clear();cancelSubscriptionAlarm();foregroundStop();owner.stopSelf()};return }
        val data=store.snapshot();val selections=readSelections(data);if(syncSelection)syncDefaultSelection(data,selections)
        if(clashApiActive && data.bool("statsEnabled"))runCatching { traffic.sampleConnections(api("/connections")) }
        clashApiActive=false;selectionEpoch.incrementAndGet();latestSelections=JSONObject();idle=false
        val old=current.get();publish(old.copy(state=RuntimeState.STOPPING.code));sampler?.cancel();sampler=null;chainTests?.cancel();chainTests=null;chainSelectionState="{}";event("chainSelections","{}");ruleUpdates?.cancel();ruleUpdates=null
        try { recordTraffic(data,engine.close(),selections);traffic.persistTraffic();connectionBytes.clear() } finally { publish(RuntimeSnapshot(generation=old.generation+1,txTotal=sessionTx,rxTotal=sessionRx));if(terminal) {appliedData=null;appliedConfig=null;activeUrlTestGroups=emptySet();managedUrlTestGroups=emptySet();lastLoggedRoundSeq.clear();cancelSubscriptionAlarm();foregroundStop();owner.stopSelf()};event("message","已断开") }
    }
    /** Returns whether the user's selection really changed the node (re-picking the stored one does not). */
    private suspend fun selectNode(id:Long):Boolean {
        val before=store.snapshot();val changed=isEffectiveNodeSwitch(before,id);val node=before.nodes.firstOrNull { it.id==id } ?: error("节点不存在")
        require(before.groups.any { it.id==node.groupId && it.enabled }) { "节点分组已禁用" }
        check(current.get().connectionState !in listOf(RuntimeState.STARTING,RuntimeState.STOPPING)) { "请等待连接操作完成" }
        if(current.get().connectionState==RuntimeState.CONNECTED) { collectTraffic(before);publish(current.get().copy(txTotal=sessionTx,rxTotal=sessionRx)) }
        val running=current.get().connectionState==RuntimeState.CONNECTED
        val previous=appliedData
        val selectionBase=if(running)previous ?: before else before
        val selectionData=selectionBase.copy(settings=selectionBase.settings+("selectedNodeId" to id.toString())+("selectedGroupId" to (selectionBase.nodes.firstOrNull{it.id==id}?.groupId ?: node.groupId).toString())+("homeAutoSelect" to "false"))
        if(running)require(selectionBase.nodes.any{it.id==id}) { "节点尚未应用，请先应用修改" }
        store.update { it.copy(settings=it.settings+("selectedNodeId" to id.toString())+("selectedGroupId" to node.groupId.toString())+("homeAutoSelect" to "false")) }
        try { if(current.get().connectionState==RuntimeState.CONNECTED && (selectionBase.bool("homeAutoSelect") || engine.configuredProxyDefault=="home-auto" || !engine.select("node-$id"))) { stopCore(terminal=false,syncSelection=false);startCore(selectionData) };syncAppliedSelection(id);if(running) {syncIdle();appliedConfig?.let {startChainTests(current.get().generation,it,selectionData)}};event("autoSelection","0");event("message","默认节点已切换") }
        catch(e:Exception) { store.update { it.copy(settings=it.settings+("selectedNodeId" to before.selectedNodeId.toString())+("selectedGroupId" to before.selectedGroupId.toString())+("homeAutoSelect" to before.setting("homeAutoSelect","false"))) };if(running && current.get().connectionState!=RuntimeState.CONNECTED)runCatching{startCore(previous)};throw e }
        return changed
    }
    private suspend fun restoreData(name:String) {
        require(name.matches(RESTORE_FILE_REGEX)) { "恢复文件名无效" }
        val file=File(noBackupFilesDir,name)
        try {
            require(file.length() in 1..64*1024*1024L) { "恢复文件大小无效" }
            val incoming=com.zane.zanebox.data.SettingDefaults.withRestoredMtuMigrationState(AppData.fromJson(file.readText(Charsets.UTF_8)),store.snapshot().settings)
            if(incoming.nodes.isNotEmpty()) { ensurePlatformInitialized();engine.validate(runtimeConfig(incoming)) }
            val running=current.get().connectionState==RuntimeState.CONNECTED
            val previousRuntime=appliedData
            val modeChanged=incoming.setting("serviceMode")!=if(vpn==null)"proxy" else "vpn"
            if(running)stopCore(terminal=false)
            val before=store.snapshot()
            val previousCounters=synchronized(counters) { JSONObject(counters.toString()) }
            val previousConnections=LinkedHashMap(connectionBytes)
            try {
                store.replace(incoming)
                synchronized(counters) { val saved=runCatching { JSONObject(incoming.setting("trafficData","{}")) }.getOrDefault(JSONObject());listOf("apps","domains","nodes").forEach { counters.put(it,saved.optJSONObject(it) ?: JSONObject()) } }
                connectionBytes.clear()
                if(running && incoming.nodes.isNotEmpty() && !modeChanged)startCore()
                if(running && (incoming.nodes.isEmpty() || modeChanged)) { foregroundStop();owner.stopSelf() }
                event("restored",JSONObject().put("modeChanged",modeChanged).put("running",running && incoming.nodes.isNotEmpty()).toString())
            } catch(failure:Exception) {
                store.replace(before)
                synchronized(counters) { listOf("apps","domains","nodes").forEach { counters.put(it,previousCounters.getJSONObject(it)) } }
                connectionBytes.clear();connectionBytes.putAll(previousConnections)
                if(running)runCatching { startCore(previousRuntime) }.onFailure { event("message","恢复已回滚，原服务需要手动重连") }
                throw failure
            }
        } finally { file.delete() }
    }
    private fun syncIdle() {
        if(current.get().connectionState!=RuntimeState.CONNECTED && appliedData==null)return
        val activeWireGuard=cachedHasActiveWireGuard()
        val interactive=power.isInteractive
        val deviceIdle=power.isDeviceIdleMode
        val next=SamplingPolicy.pauseCore(deviceIdle,interactive,subscriptionBusy || subscriptionApplying,activeWireGuard)
        if(next)engine.sleep() else engine.wake()
        if(idle!=next || ((!interactive || deviceIdle) && activeWireGuard)) {
            android.util.Log.i("LinksRuntime","idle=$next activeWireGuard=$activeWireGuard interactive=$interactive deviceIdle=$deviceIdle")
        }
        idle=next
    }
    private fun startSampler(token:Long) {
        sampler?.cancel()
        while(samplerWake.tryReceive().isSuccess) {}
        sampler=scope.launch {
            var last=SystemClock.elapsedRealtime()
            var lastControllers=0L;var lastPersist=last;var lastSubscription=0L;var statsError=false
            var trafficDirty=false;var hadRecentTraffic=false
            while(isActive && current.get().generation==token && current.get().connectionState==RuntimeState.CONNECTED) {
                val interval=SamplingPolicy.interval(power.isInteractive,visibleClients.values.any {SystemClock.elapsedRealtime()-it<15000})
                withTimeoutOrNull(interval) { samplerWake.receive() }
                if(!isActive || current.get().generation!=token || current.get().connectionState!=RuntimeState.CONNECTED) break
                val now=SystemClock.elapsedRealtime()
                val interactive=power.isInteractive
                val observed=visibleClients.values.any {now-it<15000}
                val deviceIdle=power.isDeviceIdleMode
                val data=store.snapshot()
                if((interactive || !ownsSubscriptionAlarm) && now-lastSubscription>=30000) {lastSubscription=now;checkSubscriptionUpdates()}
                if(!isActive || current.get().generation!=token || current.get().connectionState!=RuntimeState.CONNECTED) break
                val pollDue=now-lastControllers>=SamplingPolicy.controllerPollInterval(interactive,observed)
                val polled=pollDue && clashApiActive && SamplingPolicy.shouldPollControllers(interactive,observed,deviceIdle,hadRecentTraffic)
                if(polled)lastControllers=now
                val pollEpoch=selectionEpoch.get()
                val polledSelections=if(polled)readSelections(data).takeIf { it.length()>0 } else null
                if(!isActive || current.get().generation!=token || current.get().connectionState!=RuntimeState.CONNECTED) break
                val connections=if(polled && data.bool("statsEnabled"))try {api("/connections").also {statsError=false}} catch(e:CancellationException) {
                    throw e
                } catch(e:Exception) {
                    val snap=current.get()
                    if(!shouldReportSamplerError(isActive,snap.generation==token,snap.connectionState,clashApiActive)) break
                    if(!statsError){event("message","连接统计采样失败：${safeError(e)}");android.util.Log.w("LinksRuntime","connection statistics failed",e);statsError=true};null
                } else null
                access.withLock {
                    if(current.get().connectionState!=RuntimeState.CONNECTED || current.get().generation!=token) return@withLock
                    val sampledAt=SystemClock.elapsedRealtime();val duration=(sampledAt-last).coerceAtLeast(1);last=sampledAt
                    val freshPoll=polled && polledSelections!=null && selectionEpoch.get()==pollEpoch
                    if(freshPoll && polledSelections!=null) {
                        latestSelections=polledSelections
                        syncDefaultSelection(data,polledSelections)
                    }
                    val activeSelections=latestSelections
                    val traffic=engine.trackedTags.associateWith { tag -> engine.query(tag,"uplink").coerceAtLeast(0) to engine.query(tag,"downlink").coerceAtLeast(0) }
                    val (tx,rx)=recordTraffic(data,traffic,activeSelections)
                    val moved=tx>0L || rx>0L
                    hadRecentTraffic=moved
                    if(moved)trafficDirty=true
                    if(interactive || observed || moved) {
                        touchActiveUrlTestGroups(data,traffic,activeSelections)
                        syncUrlTestRounds(data)
                    }
                    val prevSnap=current.get()
                    val nextSnap=prevSnap.copy(txRate=tx*1000/duration,rxRate=rx*1000/duration,txTotal=sessionTx,rxTotal=sessionRx)
                    val shouldPublish=interactive || observed || moved ||
                        nextSnap.txRate!=prevSnap.txRate || nextSnap.rxRate!=prevSnap.rxRate ||
                        nextSnap.txTotal!=prevSnap.txTotal || nextSnap.rxTotal!=prevSnap.rxTotal ||
                        nextSnap.state!=prevSnap.state || nextSnap.error!=prevSnap.error
                    if(shouldPublish) publish(nextSnap,data)
                    if(interactive)notification("↑ ${tx*1000/duration} B/s  ↓ ${rx*1000/duration} B/s",rate=true,data=data)
                    connections?.let {try {if(this@ZaneRuntime.traffic.sampleConnections(it))trafficDirty=true} catch(e:Exception) {if(!statsError){event("message","连接统计解析失败：${safeError(e)}");statsError=true}}}
                    val persist=trafficDirty && sampledAt-lastPersist>=SamplingPolicy.persistInterval(interactive,observed)
                    if(persist) {this@ZaneRuntime.traffic.persistTraffic();lastPersist=sampledAt;trafficDirty=false}
                    if(freshPoll)syncIdle()
                    android.util.Log.d("LinksRuntime","sample interval=$interval tags=${engine.trackedTags.size} controllers=$freshPoll proxy=${latestSelections.optJSONObject("proxy")?.optString("now").orEmpty()} persisted=$persist")
                }
            }
        }
    }
    private fun collectTraffic(data:AppData):Pair<Long,Long> {
        val traffic=engine.trackedTags.associateWith { tag -> engine.query(tag,"uplink").coerceAtLeast(0) to engine.query(tag,"downlink").coerceAtLeast(0) }
        val selections=readSelections(data);syncDefaultSelection(data,selections)
        return recordTraffic(data,traffic,selections)
    }
    private fun readSelections(data:AppData):JSONObject {
        if(!clashApiActive)return JSONObject()
        val plans=cachedChainProbePlans(appliedConfig)
        if(!data.bool("statsEnabled") && !data.bool("clashApi") && !data.bool("homeAutoSelect") && activeUrlTestGroups.isEmpty() && plans.isEmpty())return JSONObject()
        val chainTags=plans.flatMap { listOfNotNull(it.front,it.landing).map { p->p.tag } }.toSet()
        val result=JSONObject();val pending=java.util.ArrayDeque(engine.trackedTags+"proxy"+chainTags);val seen=HashSet<String>()
        while(pending.isNotEmpty()) {
            val tag=pending.removeFirst()
            if(tag=="direct" || (tag.startsWith("node-") && tag !in chainTags) || !seen.add(tag))continue
            val item=runCatching {JSONObject(api("/proxies/"+java.net.URLEncoder.encode(tag,"UTF-8")))}.getOrNull() ?: continue
            result.put(tag,item)
            item.optString("now").takeIf {it.isNotBlank()}?.let{pending.add(it)}
        }
        return result
    }
    private fun syncDefaultSelection(data:AppData,selections:JSONObject) {
        val tag=selections.optJSONObject("proxy")?.optString("now").orEmpty()
        if(tag.isBlank())return
        if(tag=="home-auto") {
            val id=selections.optJSONObject(tag)?.optString("now")?.removePrefix("node-")?.toLongOrNull() ?: 0L
            if(id!=lastAutoNode) { lastAutoNode=id;event("autoSelection",id.toString()) }
            return
        }
        val previous=lastProxySelection;lastProxySelection=tag
        if(previous.isBlank() || previous==tag)return
        val id=tag.takeIf { it.startsWith("node-") }?.removePrefix("node-")?.substringBefore('-')?.toLongOrNull() ?: return
        val node=data.nodes.firstOrNull { it.id==id && data.groups.any { g->g.id==it.groupId && g.enabled } } ?: return
        syncAppliedSelection(id)
        if(data.selectedNodeId==id && data.selectedGroupId==node.groupId && !data.bool("homeAutoSelect"))return
        store.update { latest ->
            val currentNode=latest.nodes.firstOrNull { it.id==id && latest.groups.any { g->g.id==it.groupId && g.enabled } }
            if(currentNode==null)latest else latest.copy(settings=latest.settings+("selectedNodeId" to id.toString())+("selectedGroupId" to currentNode.groupId.toString())+("homeAutoSelect" to "false"))
        }
        if(data.bool("homeAutoSelect") && current.get().connectionState==RuntimeState.CONNECTED)dispatch("select",id.toString())
        event("message","默认节点已与内核同步")
    }
    private fun syncAppliedSelection(id:Long) {
        appliedData=appliedData?.let { active ->
            active.nodes.firstOrNull{it.id==id}?.let{node->active.copy(settings=active.settings+("selectedNodeId" to id.toString())+("selectedGroupId" to node.groupId.toString())+("homeAutoSelect" to "false"))} ?: active
        }
        appliedConfig=appliedData?.let {runCatching {runtimeConfig(it)}.getOrNull()}
        clashApiActive=hasClashController(appliedConfig)
        selectionEpoch.incrementAndGet()
        latestSelections=runCatching { JSONObject(latestSelections.toString()) }.getOrElse { JSONObject() }.apply {
            put("proxy",JSONObject().put("now","node-$id"))
        }
    }
    private fun recordTraffic(data:AppData,traffic:Map<String,Pair<Long,Long>>,selections:JSONObject):Pair<Long,Long> {
        fun nodeId(tag:String):Long? {
            var currentTag=tag
            val seen=HashSet<String>()
            repeat(16) {
                if(!seen.add(currentTag))return null
                if(currentTag.startsWith("node-"))return currentTag.removePrefix("node-").substringBefore('-').toLongOrNull()
                val next=selections.optJSONObject(currentTag)?.optString("now").orEmpty()
                if(next.isBlank())return if(currentTag=="proxy")data.selectedNodeId.takeIf { id->id>0 } else null
                currentTag=next
            }
            return null
        }
        var tx=0L;var rx=0L
        traffic.filterKeys { it!="direct" || data.bool("showDirectSpeed") }.forEach { (tag,bytes) ->
            val (up,down)=bytes
            tx+=up;rx+=down
            if(data.bool("statsEnabled"))nodeId(tag)?.let { id->this.traffic.addCounter("nodes",id.toString(),up,down,50) }
        }
        sessionTx+=tx;sessionRx+=rx
        return tx to rx
    }
    private fun startChainTests(token:Long,config:String,data:AppData) {
        chainTests?.cancel()
        val routed=routedChainNodes(config)
        val parents=chainParentProbes(config)
        val plans=cachedChainProbePlans(config).sortedBy {when(it.nodeId) {data.selectedNodeId->0;in routed->1;else->2}}
        if(plans.isEmpty())return
        val frontKeys=chainProbeKeys(config)
        while(chainTestsWake.tryReceive().isSuccess) {}
        chainTests=scope.launch {
            val selections=JSONObject(chainSelectionState)
            fun active()=isActive && current.get().generation==token && current.get().connectionState==RuntimeState.CONNECTED
            fun canAutoTest()=active() && SamplingPolicy.allowBackgroundAutoTest(power.isInteractive,power.isDeviceIdleMode)
            suspend fun select(tag:String,value:String):Boolean = access.withLock {
                if(!active())return@withLock false
                if(!engine.selectGroup(tag,value))return@withLock false
                selections.put(tag,value);chainSelectionState=selections.toString();event("chainSelections",chainSelectionState)
                true
            }
            fun measure(tag:String):Int {
                if(!canAutoTest())return -1
                val timeout=com.zane.zanebox.data.SettingDefaults.testTimeout(data.setting("testTimeout"))
                val path="/proxies/"+java.net.URLEncoder.encode(tag,"UTF-8")+"/delay?timeout=$timeout&url="+java.net.URLEncoder.encode(data.setting("testUrl"),"UTF-8")
                return runCatching {JSONObject(api(path,timeout=timeout+2000)).getInt("delay")}.getOrDefault(-1)
            }
            while(active()) {
                if(!SamplingPolicy.allowBackgroundAutoTest(power.isInteractive,power.isDeviceIdleMode)) {
                    chainTestsWake.receive()
                    continue
                }
                // Front candidates can be shared only within this frozen round; landing measurements are path specific.
                val frontDelays=mutableMapOf<String,Int>()
                val ready=mutableSetOf<Long>();val refreshed=mutableSetOf<String>()
                var pausedMidRound=false
                for(plan in plans) {
                    if(!canAutoTest()) { pausedMidRound=true; break }
                    try {
                        val front=plan.front
                        if(front!=null)chooseChainProbe(front,{tag->frontDelays.getOrPut(frontKeys.getValue(tag)) {measure(tag)}},{tag,value->
                            // A changed front invalidates every landing observation before switching the path.
                            if(plan.landing!=null && selections.optString(tag)!=value && !select(plan.landing.tag,plan.landing.unavailable))false else select(tag,value)
                        },::canAutoTest).also { winner->if(canAutoTest() && winner==front.unavailable)throw IllegalStateException("前置分组全部不可用") }
                        if(!canAutoTest()) { pausedMidRound=true; break }
                        plan.landing?.let {chooseChainProbe(it,::measure,{tag,value->select(tag,value)},::canAutoTest)}
                    } catch(e:Exception) {
                        if(canAutoTest())event("message","代理链 ${plan.nodeId} 测速失败：${safeError(e)}")
                    }
                    if(!canAutoTest()) { pausedMidRound=true; break }
                    ready.add(plan.nodeId)
                    for(parent in parents.filter {it.tag !in refreshed && ready.containsAll(it.dependencies)}) {
                        if(!canAutoTest()) { pausedMidRound=true; break }
                        val results=parent.members.associateWith {if(canAutoTest())measure(it)else 0}
                        if(!canAutoTest()) { pausedMidRound=true; break }
                        access.withLock {
                            if(active()) {
                                val chosen=engine.applyAutoURLTestResults(parent.tag,results)
                                selections.put(parent.tag,chosen);chainSelectionState=selections.toString();event("chainSelections",chainSelectionState)
                            }
                        }
                        refreshed.add(parent.tag)
                    }
                    if(pausedMidRound) break
                }
                if(pausedMidRound) continue
                val intervalMs=urlTestIntervalMs(data)
                delay(intervalMs)
            }
        }
    }
    private fun api(path:String,method:String="GET",timeout:Int=2000):String {
        check(current.get().connectionState==RuntimeState.CONNECTED) { "请先连接代理" }
        check(clashApiActive) { "请先启用 Clash API 或流量统计" }
        val connection=URL("http://127.0.0.1:$apiPort$path").openConnection(Proxy.NO_PROXY) as HttpURLConnection
        try {
            connection.connectTimeout=2000;connection.readTimeout=timeout;connection.instanceFollowRedirects=false;connection.requestMethod=method
            connection.setRequestProperty("Authorization","Bearer ${ownerSecret()}")
            require(connection.responseCode in 200..299) { "控制接口请求失败 (${connection.responseCode})" }
            return if(connection.responseCode==204) "{}" else connection.inputStream.use { input -> val out=java.io.ByteArrayOutputStream();val bytes=ByteArray(4096);val limit=if(path=="/connections")TrafficSamples.MAX_BYTES else 1024*1024;while(true) { val n=input.read(bytes);if(n<0)break;require(out.size()+n<=limit) { "控制响应过大" };out.write(bytes,0,n) };out.toString("UTF-8") }
        } finally { connection.disconnect() }
    }
    private fun publishTestState(batchId:Long,request:String,remaining:Collection<Long>,total:Int,completed:Int,running:Boolean,begin:Boolean=false) {
        testState=JSONObject().put("epoch",testEpoch).put("batchId",batchId).put("request",request).put("nodes",JSONArray(remaining))
            .put("total",total).put("completed",completed).put("running",running).put("begin",begin).toString()
        event("testing",testState)
    }
    private suspend fun cancelTestsLocked() {
        val old=tests
        synchronized(testStateLock) { activeTestBatch=0L }
        old?.cancel();engine.cancelTests();old?.join();tests=null
        synchronized(testStateLock) {
            val state=JSONObject(testState)
            publishTestState(state.getLong("batchId"),state.getString("request"),emptyList(),state.getInt("total"),state.getInt("completed"),false)
        }
    }
    private suspend fun cancelTestBatch(owned:Job?=null) = testAccess.withLock {
        if(owned==null || tests===owned)cancelTestsLocked() else owned.cancelAndJoin()
    }
    private class TargetRequest(val target:String,val serviceKey:String)
    /**
     * A routing-target batch commits its winner before the final running=false event. It never blocks on [access]
     * (a subscription apply holds it while joining this very job); a cancelled batch gives up instead.
     */
    private suspend fun commitTargetChoice(batchId:Long,plan:TargetPlan,pings:Map<Long,Int>) {
        while(true) {
            if(synchronized(testStateLock) { activeTestBatch!=batchId })return
            if(access.tryLock()) {
                try {
                    synchronized(testStateLock) { if(activeTestBatch==batchId)event("message",applyTargetChoice(plan,pings)) }
                } catch(e:Exception) { event("message","目标择优未完成：${safeError(e)}") }
                finally { access.unlock() }
                return
            }
            delay(10)
        }
    }
    /** Called with [access] held, so the main instance cannot be stopped or reloaded underneath the selection. */
    private fun applyTargetChoice(plan:TargetPlan,pings:Map<Long,Int>):String {
        var message=""
        // The SQLite writer lock keeps a concurrent member/target edit out of validation, selection and persistence.
        store.update { latest ->
            val running=current.get().connectionState==RuntimeState.CONNECTED
            val decision=applyTargetChoiceToData(latest,plan,pings,running,appliedConfig) { group,tag,nativeResults ->
                if(group.urlTest)engine.applyURLTestResults(group.tag,nativeResults)==tag else engine.selectGroup(group.tag,tag)
            }
            if(decision.appliedLive && decision.appliedTag!=null && plan.group!=null) {
                selectionEpoch.incrementAndGet()
                latestSelections=runCatching { JSONObject(latestSelections.toString()) }.getOrElse { JSONObject() }.apply {
                    put(plan.group.tag,JSONObject().put("now",decision.appliedTag))
                }
                syncIdle()
            }
            message=decision.message
            decision.data
        }
        return message
    }
    /** Re-applies saved target-test winners of live URLTest and selector groups, so an offline round survives connect/restart and an older selector cache. */
    private fun restoreTargetChoices(config:String):List<String> {
        val data=store.snapshot()
        val outbounds=JSONObject(config).optJSONArray("outbounds") ?: JSONArray()
        val groups=(0 until outbounds.length()).map { outbounds.getJSONObject(it) }.filter { it.optString("type")=="urltest" && !it.optBoolean("managed_test") }.associateBy { it.getString("tag") }
        val nodesByTag=data.nodes.associateBy { "node-${it.id}" }
        val failures=mutableListOf<String>()
        data.settings.forEach { (key,value) ->
            if(!key.startsWith(GROUP_SELECTION_PREFIX))return@forEach
            val tag=key.removePrefix(GROUP_SELECTION_PREFIX)
            val members=groups[tag]?.optJSONArray("outbounds")?.let { a -> HashSet<String>(a.length()).apply { for(i in 0 until a.length()) add(a.getString(i)) } } ?: return@forEach
            val node=nodesByTag[value] ?: return@forEach
            // A later all-failed round rewrites node pings to -1; the saved choice must still come back.
            val ping=savedChoiceDelay(data,tag,node.ping)
            if(value !in members || ping<=0)return@forEach
            val chosen=try { engine.applyURLTestResults(tag,mapOf(value to ping)) } catch(e:Throwable) { failures.add("$tag：${safeError(e)}");return@forEach }
            if(chosen!=value)failures.add("$tag：内核未恢复已保存的最快节点")
        }
        restorableSelectorChoices(data,config).forEach { (tag,node) ->
            val applied=try { engine.selectGroup(tag,node) } catch(e:Throwable) { failures.add("$tag：${safeError(e)}");return@forEach }
            if(!applied)failures.add("$tag：内核未恢复已保存的最快节点")
        }
        return failures.map { "已保存的目标择优未能恢复，$it" }
    }
    private fun cancelPauseableAutoTestIfScreenOff() {
        val jobToCancel=synchronized(testStateLock) {
            if(activeTestPauseOnScreenOff && !SamplingPolicy.allowBackgroundAutoTest(power.isInteractive,power.isDeviceIdleMode)) tests else null
        }
        jobToCancel?.cancel()
    }
    private suspend fun startTests(
        ids:JSONArray,
        request:String=java.util.UUID.randomUUID().toString(),
        targetRequest:TargetRequest?=null,
        quiet:Boolean=false,
        pauseOnScreenOff:Boolean=false,
        onScreenOffDeferred:(()->Unit)?=null,
    ):Job? = testAccess.withLock {
        require(request.matches(TEST_REQUEST_REGEX)) { "无效测速请求" }
        val reserveToken=synchronized(testStateLock) { manualTestReserved=true;++manualTestReserveToken }
        var launchedJob:Job?=null
        try {
            networkRefresh.suspendAndDefer()
            cancelTestsLocked()
            ensurePlatformInitialized()
        if(pauseOnScreenOff && !SamplingPolicy.shouldContinueTestBatch(true,power.isInteractive,power.isDeviceIdleMode)) {
            onScreenOffDeferred?.invoke()
            return@withLock null
        }
        val data=store.snapshot()
        val outbounds=data.nodes.associate { it.id to it.outbound }
        val plan=targetRequest?.let { TargetPlan.create(data,it.target,it.serviceKey) }
        val requested=if(targetRequest!=null)plan?.members.orEmpty() else (0 until ids.length()).map { ids.getLong(it) }.distinct()
        require(requested.size<=10000)
        val selected=requested.filter { it in outbounds }
        val selectedSet=selected.toSet()
        val memberPlans=TargetPlan.createBatch(data,selected.map { "node:$it" }).mapKeys { it.key.removePrefix("node:").toLong() }
        val batchId=++testSequence
        val remaining=selected.toMutableSet()
        var completed=0
        synchronized(testStateLock) {
            activeTestBatch=batchId
            activeTestPauseOnScreenOff=pauseOnScreenOff
            publishTestState(batchId,request,remaining,selected.size,0,selected.isNotEmpty(),begin=true)
        }
        if(selected.isEmpty()) {event("message",if(targetRequest!=null && plan==null)"分流目标已变化，已取消测速" else "没有可测速的节点");return@withLock null}
        if(!quiet)event("message","正在测试 ${selected.size} 个节点")
        val deferredByPower=java.util.concurrent.atomic.AtomicBoolean(false)
        val job=scope.launch(start=CoroutineStart.LAZY) {
            val concurrency=com.zane.zanebox.data.SettingDefaults.testConcurrency(data.setting("testConcurrency"))
            val pending=java.util.concurrent.ConcurrentLinkedQueue<NodeStatusUpdate>()
            val pings=java.util.concurrent.ConcurrentHashMap<Long,Int>()
            var finished=false
            fun canContinue():Boolean {
                if(SamplingPolicy.shouldContinueTestBatch(pauseOnScreenOff,power.isInteractive,power.isDeviceIdleMode)) return true
                deferredByPower.set(true)
                return false
            }
            fun flush() {
                val updates=generateSequence { pending.poll() }.toList();if(updates.isEmpty())return
                // Batch validation and commit share this lock with cancellation; superseded work cannot land late.
                synchronized(testStateLock) {
                    if(activeTestBatch!=batchId)return
                    var validatedData:AppData?=null
                    var validIds:Set<Long> = emptySet()
                    fun checkValid(current:AppData,id:Long):Boolean {
                        if(validatedData!==current) {
                            val latestPlans=TargetPlan.createBatch(current,updates.map { "node:${it.id}" })
                            validIds=updates.map { it.id }.filterTo(HashSet()) { uid ->
                                val basePlan=memberPlans[uid]
                                val nextPlan=latestPlans["node:$uid"]
                                basePlan!=null && nextPlan!=null && basePlan.sameAs(nextPlan)
                            }
                            validatedData=current
                        }
                        return id in validIds
                    }
                    store.updateNodeStatus(
                        updates,
                        preserveSort=quiet,
                        validate={current,update->checkValid(current,update.id)},
                        expand={current,valid->expandLatencySyncUpdates(current,valid,selectedSet)},
                    )
                    val currentNodes=store.snapshotNodesByIds(updates.map { it.id })
                    updates.forEach { update ->
                        remaining.remove(update.id);completed++
                        val current=currentNodes[update.id]
                        if(update.id in validIds && current?.outbound==update.outbound && current.ping==update.ping && current.status==update.status)
                            event("test",JSONObject().put("epoch",testEpoch).put("batchId",batchId).put("request",request).put("id",update.id).put("ping",update.ping).toString())
                    }
                    publishTestState(batchId,request,remaining,selected.size,completed,true)
                }
            }
            val flusher=launch {while(isActive){delay(1000);flush()}}
            try {
                val timeout=com.zane.zanebox.data.SettingDefaults.testTimeout(data.setting("testTimeout"))
                val testUrl=data.setting("testUrl")
                val frontDelays=java.util.Collections.synchronizedMap(mutableMapOf<String,Int>())
                val nextIndex=java.util.concurrent.atomic.AtomicInteger(0)
                val workerCount=minOf(concurrency,selected.size).coerceAtLeast(1)
                ConfigBuilder.prepareTestBatch(data).use { prepared ->
                    coroutineScope {
                        repeat(workerCount) {
                            launch {
                                val task=currentCoroutineContext()[Job]!!
                                while(true) {
                                    ensureActive()
                                    if(!canContinue()) break
                                    val idx=nextIndex.getAndIncrement()
                                    if(idx>=selected.size) break
                                    val id=selected[idx]
                                    val ping=try {engine.test(prepared.build(id),testUrl,timeout,frontDelays=frontDelays){task.isActive && canContinue()}}
                                        catch(e:Exception){if(e is CancellationException)throw e;-1}
                                    ensureActive()
                                    if(!canContinue()) break
                                    pings[id]=ping
                                    pending.add(NodeStatusUpdate(id,outbounds.getValue(id),ping,if(ping>0)3 else 1))
                                }
                            }
                        }
                    }
                }
                finished=!deferredByPower.get()
            } catch(e:CancellationException) {
                if(pauseOnScreenOff && !SamplingPolicy.shouldContinueTestBatch(true,power.isInteractive,power.isDeviceIdleMode)) {
                    deferredByPower.set(true)
                }
                throw e
            }
            catch(e:Exception) {event("message",safeError(e));throw e}
            finally {
                withContext(NonCancellable) {
                    flusher.cancelAndJoin()
                    flush()
                    if(deferredByPower.get()) onScreenOffDeferred?.invoke()
                    if(finished && plan!=null)commitTargetChoice(batchId,plan,pings)
                    synchronized(testStateLock) {
                        if(activeTestBatch==batchId) {
                            activeTestPauseOnScreenOff=false
                            publishTestState(batchId,request,emptyList(),selected.size,completed,false)
                        }
                    }
                }
            }
            if(plan==null && !quiet && !deferredByPower.get())synchronized(testStateLock) {if(activeTestBatch==batchId)event("message","测速完成：${selected.size} 个节点")}
        }
        job.invokeOnCompletion {
            val shouldResume=synchronized(testStateLock) {
                if(activeTestBatch==batchId) activeTestPauseOnScreenOff=false
                if(manualTestReserveToken==reserveToken) { manualTestReserved=false;true } else false
            }
            if(shouldResume && !destroyed && current.get().connectionState==RuntimeState.CONNECTED) {
                networkRefresh.resumeIfDeferred()
                wakeDeferredFixedSmartNodeTests()
                if(SamplingPolicy.allowBackgroundAutoTest(power.isInteractive,power.isDeviceIdleMode)) {
                    chainTestsWake.trySend(Unit)
                    scope.launch { runDeferredSubscriptionTestsIfAllowed() }
                }
            }
        }
        launchedJob=job
        synchronized(testStateLock) { tests=job }
        job.start()
        if(pauseOnScreenOff && !SamplingPolicy.shouldContinueTestBatch(true,power.isInteractive,power.isDeviceIdleMode)) {
            job.cancel()
        }
        job
        } finally {
            if(launchedJob==null) {
                val shouldResume=synchronized(testStateLock) {
                    if(manualTestReserveToken==reserveToken) { manualTestReserved=false;true } else false
                }
                if(shouldResume && !destroyed && current.get().connectionState==RuntimeState.CONNECTED) {
                    networkRefresh.resumeIfDeferred()
                    wakeDeferredFixedSmartNodeTests()
                    if(SamplingPolicy.allowBackgroundAutoTest(power.isInteractive,power.isDeviceIdleMode)) chainTestsWake.trySend(Unit)
                }
            }
        }
    }
    private fun startSpeed(request:JSONObject) {
        speedHandle.takeIf { it!=0L }?.let { runCatching { SingBoxNative.speedTestCancel(it) } };speedJob?.cancel()
        val id=request.getLong("id");val mode=when(request.optString("mode")) { "download"->"download";"upload"->"upload";"full"->"download_upload";else->"simple_download" }
        val data=store.snapshot()
        event("speed",JSONObject().put("stage","connecting").put("done",false).toString())
        speedJob=scope.launch {
            var handle=0L
            try {
                ensurePlatformInitialized()
                val task=currentCoroutineContext()[Job]!!
                engine.withSpeedTestConfig(ConfigBuilder.build(data,Purpose.TEST,id),data.setting("testUrl"),com.zane.zanebox.data.SettingDefaults.testTimeout(data.setting("testTimeout")),{task.isActive}) { config ->
                    ensureActive()
                    handle=SingBoxNative.speedTestCreate(id.toString(),config,mode,data.setting("speedTimeout","10000").toInt(),data.setting("speedServerList","https://www.speedtest.net/api/js/servers"),data.setting("speedFallbackList","https://www.speedtest.net/speedtest-servers-static.php"),data.setting("speedDownloadUrl","http://cachefly.cachefly.net/1mb.test"))
                    speedHandle=handle;SingBoxNative.speedTestStart(handle);while(isActive) {
                        val result=SingBoxNative.speedTestResult(handle)
                        event("speed",JSONObject().put("stage",result.stage).put("download",result.downloadBitsPerSecond).put("upload",result.uploadBitsPerSecond).put("latency",result.latencyMs).put("error",result.error).put("done",result.done).toString())
                        if(result.done)break
                        delay(300)
                    }
                }
            } catch(e:CancellationException) { throw e }
            catch(e:Exception) { event("speed",JSONObject().put("stage","error").put("done",true).put("error",safeError(e)).toString()) }
            finally { if(handle!=0L) { runCatching { SingBoxNative.speedTestCancel(handle);SingBoxNative.speedTestClose(handle) };if(speedHandle==handle)speedHandle=0L } }
        }
    }
    private fun startStun(server:String) {
        require(server.length in 3..253 && !server.any { it.isWhitespace() || it in "\"'/?#@" }) { "STUN服务器地址无效" }
        stunJob?.cancel();val version=++stunVersion
        event("stun",JSONObject().put("running",true).toString())
        stunJob=scope.launch {
            try { stunAccess.withLock {
                ensureActive()
                ensurePlatformInitialized()
                val result=suspendCancellableCoroutine { cont ->
                    // SingBoxNative.stunTest blocks on UDP socket timeouts; keep it off RuntimeResources' joinable scope.
                    Dispatchers.IO.dispatch(kotlin.coroutines.EmptyCoroutineContext) {
                        try { val value=SingBoxNative.stunTest(server);if(cont.isActive)cont.resumeWith(Result.success(value)) }
                        catch(t:Throwable) { if(cont.isActive)cont.resumeWith(Result.failure(t)) }
                    }
                }
                ensureActive()
                if(!destroyed && stunVersion==version)event("stun",JSONObject().put("running",false).put("success",result.success).put("text",result.text.take(16384)).toString())
            } } catch(e:CancellationException) { throw e }
            catch(e:Exception) { if(!destroyed && stunVersion==version)event("stun",JSONObject().put("running",false).put("error",safeError(e)).toString()) }
        }
    }
    private suspend fun queryIp() {
        val connected=current.get().connectionState==RuntimeState.CONNECTED;val token=current.get().generation;val data=store.snapshot()
        val url=data.setting("exitProbeUrl","https://www.cloudflare.com/cdn-cgi/trace")
        val body=if(connected)withTimeout(8000) { suspendCancellableCoroutine<String> { continuation ->
            val task=scope.launch {
                try { val text=SingBoxNative.httpGetViaBox(url,8000);require(text.length<=16384);if(continuation.isActive)continuation.resumeWith(Result.success(text)) }
                catch(e:Exception) { if(continuation.isActive)continuation.resumeWith(Result.failure(e)) }
            }
            continuation.invokeOnCancellation { task.cancel() }
        } } else {
        val connection=URL(url).openConnection(Proxy.NO_PROXY) as HttpURLConnection
        try {
            connection.connectTimeout=6000;connection.readTimeout=6000;connection.instanceFollowRedirects=false
            require(connection.responseCode==200) { "出口查询失败 (${connection.responseCode})" }
            connection.inputStream.bufferedReader().use { r->val out=StringBuilder();val chars=CharArray(2048);while(true) { val n=r.read(chars);if(n<0)break;require(out.length+n<=16384) { "出口查询响应过大" };out.append(chars,0,n) };out.toString() }
        } finally { connection.disconnect() }
        }
        val ip=body.lineSequence().firstOrNull { it.startsWith("ip=") }?.substringAfter('=') ?: runCatching { JSONObject(body).optString("ip") }.getOrDefault(body.trim())
        require(ip.matches(IP_LITERAL_REGEX)) { "出口返回格式无效" }
        if(current.get().generation==token)event("ip",ip)
    }
    private fun startRuleUpdates() {
        ruleUpdates?.cancel();ruleUpdates=scope.launch {
            val failureCounts=HashMap<String,Int>()
            val nextRetryAt=HashMap<String,Long>()
            delay(when(store.snapshot().setting("rulesUpdateDelay","30s")){"0s"->0L;"15s"->15000L;"1m"->60000L;"5m"->300000L;else->30000L})
            while(isActive) {
            val data=store.snapshot();val now=System.currentTimeMillis()
            val interval=when(data.setting("rulesUpdateInterval")){"off"->Long.MAX_VALUE;"6h"->6L*3600000;"12h"->12L*3600000;"3d"->3L*86400000;"7d"->7L*86400000;else->24L*3600000}
            data.settings.filterKeys { it.startsWith("smartUrl.") }.forEach { (key,url) ->
                if(url.isNotBlank() && com.zane.zanebox.subscription.SubscriptionClient.ruleSetFormat(url)!="binary") {
                    val service=key.substringAfter('.');val previous=data.setting("smartUpdated.$service","0").toLongOrNull() ?: 0
                    val retryAfter=nextRetryAt[service] ?: 0L
                    if(now-previous>=interval && now>=retryAfter) runCatching {
                        val content=com.zane.zanebox.subscription.SubscriptionClient.fetchSmartRules(url,data.settings)
                        require(content.toByteArray().size<=4*1024*1024)
                        store.update { d->com.zane.zanebox.config.applySmartRuleUpdate(d,service,data,content,now=now) }
                        failureCounts.remove(service)
                        nextRetryAt.remove(service)
                        event("message","${service} 规则已更新，应用修改后生效")
                    }.onFailure {
                        val count=(failureCounts[service] ?: 0)+1
                        failureCounts[service]=count
                        nextRetryAt[service]=now+SubscriptionScheduler.backoffDelayMs(count)
                        event("message","规则更新失败：$service")
                    }
                }
            }
            val currentTime=System.currentTimeMillis()
            val wait=if(interval==Long.MAX_VALUE)Long.MAX_VALUE else store.snapshot().settings.filterKeys { it.startsWith("smartUrl.") }.mapNotNull { (key,url) ->
                if(url.isBlank() || com.zane.zanebox.subscription.SubscriptionClient.ruleSetFormat(url)=="binary")null
                else {
                    val service=key.substringAfter('.')
                    val retryAfter=nextRetryAt[service]
                    val targetAt=retryAfter ?: ((store.snapshot().setting("smartUpdated.$service","0").toLongOrNull() ?: 0)+interval)
                    (targetAt-currentTime).coerceAtLeast(300000L)
                }
            }.minOrNull() ?: Long.MAX_VALUE
            delay(wait)
        } }
    }
    private fun fixedSmartNodeIds(data:AppData):List<Long> {
        if(data.setting("routeMode")!="rule") return emptyList()
        val enabledGroupIds=data.groups.filter { it.enabled }.mapTo(HashSet()) { it.id }
        val customLegacy=if(data.settings.containsKey("smartRules.custom") || data.settings.containsKey("smart.custom.target")) listOf("custom") else emptyList()
        val keys=(com.zane.zanebox.config.builtinSmartRuleFiles.keys + customLegacy +
            data.settings.keys.filter { it.startsWith("smartCustom.") && it.endsWith(".name") }
                .map { it.removePrefix("smartCustom.").removeSuffix(".name") }).distinct()
        val nodesById=data.nodes.associateBy { it.id }
        val ids=LinkedHashSet<Long>()
        for(key in keys) {
            val target=com.zane.zanebox.config.smartTarget(data,key)
            if(!target.startsWith("node:")) continue
            val id=target.removePrefix("node:").toLongOrNull() ?: continue
            val node=nodesById[id] ?: continue
            if(node.groupId !in enabledGroupIds) continue
            if(runCatching { JSONObject(node.outbound).optString("type")=="custom" }.getOrDefault(false)) continue
            ids.add(id)
        }
        return ids.toList()
    }
    private suspend fun runFixedSmartNodeRound(
        token:Long,
        powerMode:String,
        testUrl:String,
        timeout:Int,
        concurrency:Int,
        nodeIds:List<Long>,
        outbounds:Map<Long,String>,
        memberPlans:Map<Long,TargetPlan>,
    ) {
        if(destroyed || current.get().connectionState!=RuntimeState.CONNECTED || current.get().generation!=token) return
        val reserveEpoch=synchronized(testStateLock) {
            if(manualTestReserved || tests?.isActive==true) throw FixedRoundSupersededException()
            manualTestReserveToken
        }
        val roundData=appliedData ?: store.snapshot()
        val frontDelays=java.util.Collections.synchronizedMap(mutableMapOf<String,Int>())
        val nextIndex=java.util.concurrent.atomic.AtomicInteger(0)
        val workerCount=minOf(concurrency,nodeIds.size).coerceAtLeast(1)
        val results=ConcurrentHashMap<Long,Int>()
        fun isSuperseded():Boolean = synchronized(testStateLock) {
            manualTestReserved || tests?.isActive==true || manualTestReserveToken!=reserveEpoch
        }
        ConfigBuilder.prepareTestBatch(roundData).use { prepared ->
            coroutineScope {
                val parentJob=coroutineContext[Job]
                repeat(workerCount) {
                    launch(Dispatchers.IO) {
                        val task=currentCoroutineContext()[Job] ?: return@launch
                        while(true) {
                            ensureActive()
                            if(destroyed || current.get().connectionState!=RuntimeState.CONNECTED || current.get().generation!=token) {
                                throw CancellationException("fixed smart node test stopped")
                            }
                            if(isSuperseded()) throw FixedRoundSupersededException()
                            val idx=nextIndex.getAndIncrement()
                            if(idx>=nodeIds.size) break
                            val id=nodeIds[idx]
                            val ping=try {
                                engine.test(prepared.build(id),testUrl,timeout,frontDelays=frontDelays) {
                                    task.isActive && !isSuperseded() && current.get().generation==token
                                }
                            } catch(e:CancellationException) {
                                // Only convert child cancellation into RoundSuperseded when the parent round is still alive
                                // and a manual test preempted this round; never swallow real scope/service cancellation.
                                if(parentJob?.isActive==true && !destroyed && current.get().connectionState==RuntimeState.CONNECTED && current.get().generation==token && isSuperseded()) {
                                    throw FixedRoundSupersededException()
                                }
                                throw e
                            } catch(_:Exception) { -1 }
                            ensureActive()
                            if(isSuperseded()) throw FixedRoundSupersededException()
                            results[id]=ping
                        }
                    }
                }
            }
        }
        if(destroyed || current.get().connectionState!=RuntimeState.CONNECTED || current.get().generation!=token) return
        if(isSuperseded() || results.size<nodeIds.size) throw FixedRoundSupersededException()
        val idsSet=nodeIds.toSet()
        val updates=nodeIds.mapNotNull { id ->
            val outbound=outbounds[id] ?: return@mapNotNull null
            val ping=results[id] ?: return@mapNotNull null
            NodeStatusUpdate(id,outbound,ping,if(ping>0) 3 else 1)
        }
        if(updates.isEmpty()) return
        val succeeded=updates.count { it.ping>0 }
        val failedCount=updates.size-succeeded
        var writeSucceeded=false
        val committed=synchronized(testStateLock) {
            if(destroyed || current.get().connectionState!=RuntimeState.CONNECTED || current.get().generation!=token) return
            if(manualTestReserved || tests?.isActive==true || manualTestReserveToken!=reserveEpoch) return@synchronized false
            var validatedData:AppData?=null
            var validIds:Set<Long> = emptySet()
            fun checkValid(currentData:AppData,id:Long):Boolean {
                if(validatedData!==currentData) {
                    val latestPlans=TargetPlan.createBatch(currentData,updates.map { "node:${it.id}" })
                    validIds=updates.map { it.id }.filterTo(HashSet()) { uid ->
                        val basePlan=memberPlans[uid]
                        val nextPlan=latestPlans["node:$uid"]
                        basePlan!=null && nextPlan!=null && basePlan.sameAs(nextPlan)
                    }
                    validatedData=currentData
                }
                return id in validIds
            }
            writeSucceeded=commitFixedSmartNodeStatus(
                commit={
                    store.updateNodeStatus(
                        updates,
                        preserveSort=true,
                        validate={ currentData,update -> checkValid(currentData,update.id) },
                        expand={ currentData,valid -> expandLatencySyncUpdates(currentData,valid,idsSet) },
                    )
                },
                onChanged={ event("nodeStatusUpdated","") },
                onCommitError={ err -> android.util.Log.w("LinksAutoTest","fixed smart node status write failed: ${err.message}") },
            )
            true
        }
        if(!committed) throw FixedRoundSupersededException()
        if(writeSucceeded) {
            lastFixedNodeTestMs=SystemClock.elapsedRealtime()
        }
        android.util.Log.i("LinksAutoTest","mode=$powerMode fixedSmartNodes=${nodeIds.size} success=$succeeded failed=$failedCount writeSucceeded=$writeSucceeded")
    }
    private fun cancelFixedSmartNodeTests() {
        synchronized(fixedNodeLock) {
            activeFixedSchedule?.let {
                it.deferred=false
                it.job?.cancel()
            }
            activeFixedSchedule=null
        }
    }
    private fun wakeDeferredFixedSmartNodeTests():Boolean {
        val schedule=synchronized(fixedNodeLock) { activeFixedSchedule }
        if(schedule!=null && schedule.deferred) {
            schedule.wake.trySend(Unit)
            return true
        }
        return false
    }
    private fun startFixedSmartNodeTests(token:Long,data:AppData,onlyIfDue:Boolean=false) {
        val nodeIds=fixedSmartNodeIds(data)
        if(nodeIds.isEmpty()) {
            if(!onlyIfDue) cancelFixedSmartNodeTests()
            return
        }
        val intervalMs=urlTestIntervalMs(data)
        val powerMode=data.setting("autoTestPowerMode")
        val testUrl=data.setting("testUrl")
        val timeout=com.zane.zanebox.data.SettingDefaults.testTimeout(data.setting("testTimeout"))
        val concurrency=com.zane.zanebox.data.SettingDefaults.testConcurrency(data.setting("testConcurrency"))
        val idSet=nodeIds.toSet()
        val outbounds=data.nodes.filter { it.id in idSet }.associate { it.id to it.outbound }
        val memberPlans=TargetPlan.createBatch(data,nodeIds.map { "node:$it" }).mapKeys { it.key.removePrefix("node:").toLong() }
        synchronized(fixedNodeLock) {
            if(onlyIfDue) {
                if(activeFixedSchedule?.job?.isActive==true) return
                if(SystemClock.elapsedRealtime()-lastFixedNodeTestMs<intervalMs) return
            } else {
                activeFixedSchedule?.let {
                    it.deferred=false
                    it.job?.cancel()
                }
            }
            val schedule=FixedNodeSchedule()
            activeFixedSchedule=schedule
            schedule.job=scope.launch {
                try {
                    while(isActive && !destroyed && current.get().generation==token && current.get().connectionState==RuntimeState.CONNECTED) {
                        if(!SamplingPolicy.allowBackgroundAutoTest(power.isInteractive,power.isDeviceIdleMode)) {
                            schedule.deferred=true
                            // Re-check after publishing deferred so a concurrent screen-on wake cannot be missed.
                            if(SamplingPolicy.allowBackgroundAutoTest(power.isInteractive,power.isDeviceIdleMode)) {
                                schedule.deferred=false
                                continue
                            }
                            schedule.wake.receive()
                            schedule.deferred=false
                            continue
                        }
                        var superseded=false
                        try {
                            runFixedSmartNodeRound(token,powerMode,testUrl,timeout,concurrency,nodeIds,outbounds,memberPlans)
                            schedule.deferred=false
                        } catch(_:FixedRoundSupersededException) {
                            superseded=true
                            schedule.deferred=true
                        } catch(e:CancellationException) {
                            throw e
                        } catch(_:Exception) {
                            // Keep periodic fixed-node monitoring alive across transient errors.
                        }
                        if(superseded) {
                            if(synchronized(testStateLock) { manualTestReserved || tests?.isActive==true }) {
                                schedule.wake.receive()
                            }
                            continue
                        }
                        if(powerMode=="saving") break
                        delay(intervalMs)
                    }
                } finally {
                    synchronized(fixedNodeLock) {
                        if(activeFixedSchedule===schedule) activeFixedSchedule=null
                    }
                }
            }
        }
    }
    private fun urlTestIntervalMs(data:AppData):Long {
        val interval=data.setting("urlTestInterval","5m")
        val count=interval.takeWhile {it.isDigit()}.toLongOrNull() ?: 5L
        val multiplier=when(interval.dropWhile {it.isDigit()}) {"ms"->1L;"s"->1000L;"h"->3600000L;else->60000L}
        return (count.coerceAtMost(Long.MAX_VALUE/multiplier)*multiplier).coerceAtLeast(1000L)
    }
    private fun prepareAutoTestState(config:String) {
        activeUrlTestGroups=SamplingPolicy.activeUrlTestGroups(config)
        managedUrlTestGroups=chainParentProbes(config).mapTo(LinkedHashSet()) {it.tag}.intersect(activeUrlTestGroups)
        lastLoggedRoundSeq.clear()
        inexactAlarmWarned=false
    }
    @Synchronized private fun cancelAutoTestAlarm() {
        if(ownsAutoTestAlarm){getSystemService(android.app.AlarmManager::class.java).cancel(autoTestAlarm);ownsAutoTestAlarm=false}
    }
    @Synchronized private fun armAutoTestAlarm() {
        // Unmanaged URLTest groups are scheduled solely by Go's pause-aware URLTestGroup ticker while
        // interactive (with screen-on catch-up in onScreenOnAutoTest). Keep the duplicate AlarmManager
        // wakeup cancelled to avoid dual-scheduling and repeated setExactAndAllowWhileIdle churn.
        cancelAutoTestAlarm()
    }
    @Synchronized private fun onAutoTestAlarm() {
        ownsAutoTestAlarm=false
        val data=appliedData ?: return
        if(destroyed || data.setting("autoTestPowerMode")!="normal" || current.get().connectionState!=RuntimeState.CONNECTED || !SamplingPolicy.allowBackgroundAutoTest(power.isInteractive,power.isDeviceIdleMode)) {
            cancelAutoTestAlarm();return
        }
        if(autoTestJob?.isActive==true)return
        val unmanagedGroups=activeUrlTestGroups-managedUrlTestGroups
        val hasDue=unmanagedGroups.any {tag -> engine.urlTestDueIn(tag)==0L || engine.urlTestInFlight(tag)}
        if(!hasDue) {armAutoTestAlarm();return}
        val token=current.get().generation
        val lock=power.newWakeLock(android.os.PowerManager.PARTIAL_WAKE_LOCK,"zanebox:auto-test").apply {setReferenceCounted(false);acquire(90_000L)}
        val job=scope.launch(start=CoroutineStart.LAZY) {withRuntimeReady(ready) {runDueAutoTests(token,idleLimitMs=0L)}}
        autoTestJob=job
        job.invokeOnCompletion {
            if(lock.isHeld)lock.release()
            synchronized(this@ZaneRuntime) {if(autoTestJob===job)autoTestJob=null}
            armAutoTestAlarm()
        }
        job.start()
    }
    private suspend fun runDeferredSubscriptionTestsIfAllowed() {
        if(!SamplingPolicy.shouldMeasureSubscriptionImmediately(power.isInteractive,power.isDeviceIdleMode)) return
        if(manualTestReserved || tests?.isActive==true) return
        val groupIds=synchronized(testStateLock) {
            if(deferredSubscriptionTestGroups.isEmpty()) return
            deferredSubscriptionTestGroups.toList().also { deferredSubscriptionTestGroups.clear() }
        }
        val latest=store.snapshot()
        val enabled=latest.groups.filter { it.enabled }.mapTo(HashSet()) { it.id }
        val ids=latest.nodes.filter { it.groupId in groupIds && it.groupId in enabled }.map { it.id }
        if(ids.isEmpty()) return
        runCatching {
            startTests(
                JSONArray(ids),
                quiet=true,
                pauseOnScreenOff=true,
                onScreenOffDeferred={ synchronized(testStateLock) { deferredSubscriptionTestGroups.addAll(groupIds) } },
            )
        }
            .onFailure {
                synchronized(testStateLock) { deferredSubscriptionTestGroups.addAll(groupIds) }
                android.util.Log.w("LinksRuntime","deferred subscription measurement failed",it)
            }
    }
    private suspend fun onScreenOnAutoTest() {
        val data=appliedData ?: return
        if(!SamplingPolicy.allowBackgroundAutoTest(power.isInteractive,power.isDeviceIdleMode))return
        runDeferredSubscriptionTestsIfAllowed()
        val wokenFixed=wakeDeferredFixedSmartNodeTests()
        if(data.setting("autoTestPowerMode")!="normal" && !wokenFixed) {
            startFixedSmartNodeTests(current.get().generation,data,onlyIfDue=true)
        }
        var scheduledNetRefresh=false
        if(deferredNetworkRefresh) {
            deferredNetworkRefresh=false
            val sig=platform.currentNetworkSignature()
            if(sig.isNotBlank()) {
                networkRefresh.reset("")
                networkRefresh.onNetworkChanged(sig,true)
                scheduledNetRefresh=true
            }
        }
        if(!scheduledNetRefresh) {
            chainTestsWake.trySend(Unit)
        }
        val unmanagedGroups=activeUrlTestGroups-managedUrlTestGroups
        if(unmanagedGroups.any {engine.urlTestDueIn(it)==0L}) {
            runDueAutoTests(current.get().generation,idleLimitMs=0L)
        }
        armAutoTestAlarm()
    }
    private fun touchActiveUrlTestGroups(data:AppData,traffic:Map<String,Pair<Long,Long>>,selections:JSONObject) {
        val touched=LinkedHashSet<String>()
        traffic.forEach { (tag,bytes) ->
            if(bytes.first<=0L && bytes.second<=0L)return@forEach
            var currentTag=tag
            val seen=HashSet<String>()
            while(currentTag.isNotBlank() && seen.add(currentTag)) {
                if(currentTag in activeUrlTestGroups) {
                    engine.urlTestTouch(currentTag)
                    touched.add(currentTag)
                }
                currentTag=selections.optJSONObject(currentTag)?.optString("now").orEmpty()
            }
        }
        val unmanagedTouched=touched-managedUrlTestGroups
        if(unmanagedTouched.isEmpty() || data.setting("autoTestPowerMode")!="saving")return
        if(!SamplingPolicy.allowBackgroundAutoTest(power.isInteractive,power.isDeviceIdleMode))return
        if(unmanagedTouched.any {engine.urlTestDueIn(it)==0L} && autoTestJob?.isActive!=true) {
            val token=current.get().generation
            val job=scope.launch {runDueAutoTests(token,idleLimitMs=0L,onlyTags=unmanagedTouched)}
            autoTestJob=job
            job.invokeOnCompletion {synchronized(this@ZaneRuntime) {if(autoTestJob===job)autoTestJob=null}}
        }
    }
    private fun syncUrlTestRounds(data:AppData) {
        val mode=data.setting("autoTestPowerMode")
        for(tag in activeUrlTestGroups) {
            if(tag in managedUrlTestGroups)continue
            val parts=engine.urlTestRoundInfo(tag).split(',')
            if(parts.size!=5)continue
            val seq=parts[0].toLongOrNull() ?: continue
            if(seq<=(lastLoggedRoundSeq[tag] ?: 0L))continue
            val startBootMs=parts[1].toLongOrNull() ?: continue
            val durationMs=parts[2].toLongOrNull() ?: continue
            val success=parts[3].toIntOrNull() ?: continue
            val total=parts[4].toIntOrNull() ?: continue
            lastLoggedRoundSeq[tag]=seq
            val ageMs=(SystemClock.elapsedRealtime()-startBootMs).coerceAtLeast(0L)
            val failedCount=(total-success).coerceAtLeast(0)
            android.util.Log.i("LinksAutoTest","mode=$mode group=$tag startBootMs=$startBootMs ageMs=$ageMs durationMs=$durationMs success=$success failed=$failedCount")
        }
    }
    private suspend fun refreshSmartLatencyOnNetworkChange(refreshEpoch:Long):RefreshOutcome {
        if(!SamplingPolicy.allowBackgroundAutoTest(power.isInteractive,power.isDeviceIdleMode)) {
            deferredNetworkRefresh=true
            return RefreshOutcome.SKIPPED
        }
        val (token,data)=access.withLock {
            if(destroyed || current.get().connectionState!=RuntimeState.CONNECTED || !networkRefresh.isEpochActive(refreshEpoch)) return RefreshOutcome.SKIPPED
            current.get().generation to (appliedData ?: return RefreshOutcome.SKIPPED)
        }
        if(manualTestReserved || tests?.isActive==true) return RefreshOutcome.DEFERRED
        val routeMode=data.setting("routeMode")
        if(routeMode=="direct") {
            if(chainTests?.isActive==true && SamplingPolicy.allowBackgroundAutoTest(power.isInteractive,power.isDeviceIdleMode)) chainTestsWake.trySend(Unit)
            return RefreshOutcome.SKIPPED
        }
        val enabledGroupIds=data.groups.filter { it.enabled }.mapTo(HashSet()) { it.id }
        val activeTargets=buildList {
            if(routeMode!="global") {
                val customLegacy=if(data.settings.containsKey("smartRules.custom") || data.settings.containsKey("smart.custom.target")) listOf("custom") else emptyList()
                val keys=com.zane.zanebox.config.builtinSmartRuleFiles.keys + customLegacy +
                    data.settings.keys.filter { it.startsWith("smartCustom.") && it.endsWith(".name") }
                        .map { it.removePrefix("smartCustom.").removeSuffix(".name") }
                keys.distinct().forEach { key ->
                    val target=com.zane.zanebox.config.smartTarget(data,key)
                    if(target !in listOf("off","direct","block")) add(target)
                }
            }
        }.distinct()
        val candidateIds=LinkedHashSet<Long>().apply {
            if(data.bool("homeAutoSelect")) {
                data.nodes.forEach { n ->
                    if(n.groupId in enabledGroupIds && runCatching { JSONObject(n.outbound).optString("type")!="custom" }.getOrDefault(false)) {
                        add(n.id)
                    }
                }
            } else if(data.selectedNodeId>0) {
                add(data.selectedNodeId)
            }
            activeTargets.forEach { target ->
                runCatching { ConfigBuilder.smartTargetNodeIds(data,target) }.getOrDefault(emptyList()).forEach { add(it) }
            }
        }
        val outbounds=data.nodes.associate { it.id to it.outbound }
        val idsToTest=candidateIds.filter { it in outbounds }
        if(idsToTest.isEmpty()) {
            if(chainTests?.isActive==true && SamplingPolicy.allowBackgroundAutoTest(power.isInteractive,power.isDeviceIdleMode)) chainTestsWake.trySend(Unit)
            return RefreshOutcome.SKIPPED
        }
        val idsSet=idsToTest.toSet()
        val memberPlans=TargetPlan.createBatch(data,idsToTest.map { "node:$it" }).mapKeys { it.key.removePrefix("node:").toLong() }
        val url=data.setting("testUrl")
        val timeout=com.zane.zanebox.data.SettingDefaults.testTimeout(data.setting("testTimeout"))
        val concurrency=com.zane.zanebox.data.SettingDefaults.testConcurrency(data.setting("testConcurrency"))
        val frontDelays=java.util.Collections.synchronizedMap(mutableMapOf<String,Int>())
        val nextIndex=java.util.concurrent.atomic.AtomicInteger(0)
        val workerCount=minOf(concurrency,idsToTest.size).coerceAtLeast(1)
        val results=ConcurrentHashMap<Long,Int>()
        val deferredByPower=java.util.concurrent.atomic.AtomicBoolean(false)
        fun powerAllowed():Boolean {
            if(SamplingPolicy.allowBackgroundAutoTest(power.isInteractive,power.isDeviceIdleMode))return true
            deferredByPower.set(true)
            deferredNetworkRefresh=true
            return false
        }
        try {
            ConfigBuilder.prepareTestBatch(data).use { prepared ->
                coroutineScope {
                    repeat(workerCount) {
                        launch(Dispatchers.IO) {
                            val task=currentCoroutineContext()[Job] ?: return@launch
                            while(true) {
                                ensureActive()
                                if(!powerAllowed()) {
                                    throw CancellationException("network refresh deferred on screen off")
                                }
                                if(destroyed || current.get().connectionState!=RuntimeState.CONNECTED || current.get().generation!=token || manualTestReserved || tests?.isActive==true || !networkRefresh.isEpochActive(refreshEpoch)) {
                                    throw CancellationException("network refresh superseded")
                                }
                                val idx=nextIndex.getAndIncrement()
                                if(idx>=idsToTest.size) break
                                val id=idsToTest[idx]
                                val ping=try { engine.test(prepared.build(id),url,timeout,frontDelays=frontDelays){task.isActive && !manualTestReserved && tests?.isActive!=true && networkRefresh.isEpochActive(refreshEpoch) && powerAllowed()} }
                                    catch(e:Exception) { if(e is CancellationException) throw e;-1 }
                                ensureActive()
                                if(!powerAllowed()) {
                                    throw CancellationException("network refresh deferred on screen off")
                                }
                                if(manualTestReserved || tests?.isActive==true || !networkRefresh.isEpochActive(refreshEpoch)) throw CancellationException("network refresh superseded")
                                results[id]=ping
                            }
                        }
                    }
                }
            }
        } catch(e:CancellationException) {
            if(deferredByPower.get()) {
                return RefreshOutcome.SKIPPED
            }
            throw e
        }
        if(deferredByPower.get() || !powerAllowed()) {
            return RefreshOutcome.SKIPPED
        }
        if(destroyed || current.get().connectionState!=RuntimeState.CONNECTED || current.get().generation!=token || !networkRefresh.isEpochActive(refreshEpoch)) return RefreshOutcome.SKIPPED
        val updates=results.mapNotNull { (id,ping) ->
            val outbound=outbounds[id] ?: return@mapNotNull null
            NodeStatusUpdate(id,outbound,ping,if(ping>0) 3 else 1)
        }
        var committedSucceeded=0
        val outcome:RefreshOutcome=synchronized(testStateLock) {
            if(destroyed || current.get().connectionState!=RuntimeState.CONNECTED || current.get().generation!=token || !networkRefresh.isEpochActive(refreshEpoch)) {
                RefreshOutcome.SKIPPED
            } else if(manualTestReserved || tests?.isActive==true) {
                RefreshOutcome.DEFERRED
            } else {
                var validatedData:AppData?=null
                var validIds:Set<Long> = emptySet()
                fun checkValid(currentData:AppData,id:Long):Boolean {
                    if(validatedData!==currentData) {
                        val latestPlans=TargetPlan.createBatch(currentData,updates.map { "node:${it.id}" })
                        validIds=updates.map { it.id }.filterTo(HashSet()) { uid ->
                            val basePlan=memberPlans[uid]
                            val nextPlan=latestPlans["node:$uid"]
                            basePlan!=null && nextPlan!=null && basePlan.sameAs(nextPlan)
                        }
                        validatedData=currentData
                    }
                    return id in validIds
                }
                commitNetworkRefreshStatus(
                    hasUpdates=updates.isNotEmpty(),
                    commit={ onValidatedPositive, onRejectedPositive ->
                        store.updateNodeStatus(
                            updates,
                            preserveSort=true,
                            validate={ currentData,update ->
                                val ok=checkValid(currentData,update.id)
                                if(ok && update.ping>0) onValidatedPositive()
                                ok
                            },
                            expand={ currentData,valid -> expandLatencySyncUpdates(currentData,valid,idsSet) },
                            onRejected={ update -> if(update.ping>0) onRejectedPositive() },
                        )
                    },
                    onChanged={ event("nodeStatusUpdated","") },
                    onCommitError={ err -> android.util.Log.w("LinksNetwork","network-change status commit failed: ${err.message}",err) },
                    onCommittedSucceeded={ committedSucceeded=it },
                )
            }
        }
        if(outcome==RefreshOutcome.SKIPPED) return RefreshOutcome.SKIPPED
        if(outcome==RefreshOutcome.DEFERRED && (manualTestReserved || tests?.isActive==true)) return RefreshOutcome.DEFERRED
        if(!powerAllowed()) {
            return RefreshOutcome.SKIPPED
        }
        runDueAutoTests(token,idleLimitMs=0L)
        if(!powerAllowed()) {
            return RefreshOutcome.SKIPPED
        }
        val activeConfig=appliedConfig
        val activeData=appliedData
        if(activeConfig!=null && activeData!=null && current.get().connectionState==RuntimeState.CONNECTED && current.get().generation==token &&
            (managedUrlTestGroups.isNotEmpty() || cachedChainProbePlans(activeConfig).isNotEmpty())) {
            startChainTests(token,activeConfig,activeData)
        }
        android.util.Log.i("LinksNetwork","network-change smart latency refresh total=${idsToTest.size} succeeded=$committedSucceeded outcome=$outcome")
        return outcome
    }
    private suspend fun runDueAutoTests(token:Long,idleLimitMs:Long,onlyTags:Set<String>?=null) {
        val data=access.withLock {
            if(current.get().connectionState!=RuntimeState.CONNECTED || current.get().generation!=token)return
            appliedData ?: return
        }
        val targets=activeUrlTestGroups.filter {it !in managedUrlTestGroups && (onlyTags==null || it in onlyTags)}
        var triggered=false
        for(tag in targets) {if(engine.urlTestIfDue(tag,idleLimitMs))triggered=true}
        if(triggered || targets.any {engine.urlTestInFlight(it)}) {
            val deadline=SystemClock.elapsedRealtime()+com.zane.zanebox.data.SettingDefaults.testTimeout(data.setting("testTimeout"))+2000L
            while(SystemClock.elapsedRealtime()<deadline && targets.any {engine.urlTestInFlight(it)})delay(150)
        }
        access.withLock {
            if(current.get().connectionState==RuntimeState.CONNECTED && current.get().generation==token) {
                appliedData?.let {syncUrlTestRounds(it)}
            }
        }
    }
    @Synchronized private fun cancelSubscriptionAlarm() {
        if(ownsSubscriptionAlarm){getSystemService(android.app.AlarmManager::class.java).cancel(subscriptionAlarm);ownsSubscriptionAlarm=false}
        armedSubscriptionAlarmAt=-1L
    }
    @Synchronized private fun armSubscriptionAlarm() {
        val alarms=getSystemService(android.app.AlarmManager::class.java)
        if(destroyed){cancelSubscriptionAlarm();return}
        val next=if(current.get().connectionState==RuntimeState.CONNECTED)store.snapshot().groups.filter{runCatching{SubscriptionPlan.scheduled(it)}.getOrDefault(false)}.minOfOrNull{SubscriptionPlan.nextAt(it)} else null
        if(next==null)cancelSubscriptionAlarm()
        else {
            val now=System.currentTimeMillis()
            val at=SubscriptionScheduler.clampNextAttempt(next,now,MIN_SUBSCRIPTION_ALARM_DELAY_MS)
            if(ownsSubscriptionAlarm && armedSubscriptionAlarmAt==at) return
            if(Build.VERSION.SDK_INT<31 || alarms.canScheduleExactAlarms())try {
                alarms.setExactAndAllowWhileIdle(android.app.AlarmManager.RTC_WAKEUP,at,subscriptionAlarm)
            } catch(_:SecurityException) {alarms.setAndAllowWhileIdle(android.app.AlarmManager.RTC_WAKEUP,at,subscriptionAlarm)}
            else alarms.setAndAllowWhileIdle(android.app.AlarmManager.RTC_WAKEUP,at,subscriptionAlarm)
            ownsSubscriptionAlarm=true
            armedSubscriptionAlarmAt=at
        }
    }
    @Synchronized private fun checkSubscriptionUpdates() {
        if(destroyed || current.get().connectionState!=RuntimeState.CONNECTED || subscriptionUpdates?.isActive==true)return
        val due=store.snapshot().groups.filter{runCatching{SubscriptionPlan.scheduled(it) && SubscriptionPlan.nextAt(it)<=System.currentTimeMillis()}.getOrDefault(false)}
        if(due.isEmpty()){armSubscriptionAlarm();return}
        subscriptionUpdates=scope.launch {
            subscriptionBusy=true
            access.withLock {syncIdle()}
            try {
                for(group in due) {
                    if(current.get().connectionState!=RuntimeState.CONNECTED)break
                    val budgetMs=SamplingPolicy.subscriptionApplyWakeLockTimeoutMs(power.isInteractive,power.isDeviceIdleMode)
                    val lock=(getSystemService(Context.POWER_SERVICE) as android.os.PowerManager).newWakeLock(android.os.PowerManager.PARTIAL_WAKE_LOCK,"zanebox:subscription").apply{setReferenceCounted(false);acquire(budgetMs)}
                    try {withTimeout(budgetMs) {
                        val pending=JSONObject(group.options).optJSONObject("subscriptionRuntime")?.optString("state") in setOf("applying","apply-error")
                        val updated=if(pending)group else SubscriptionUpdater.update(store,group,this@ZaneRuntime,connected=true,automatic=true)
                        // The :bg process must not initialize a second WorkManager instance.
                        SubscriptionScheduler.apply(this@ZaneRuntime,store,updated,automatic=true,schedule=false)
                    }} catch(e:TimeoutCancellationException) {event("message","后台订阅更新超时，将自动重试")}
                    catch(e:CancellationException) {throw e}
                    catch(e:Exception) {event("message","后台订阅更新未完成，将自动重试：${safeError(e)}")}
                    finally {if(lock.isHeld)lock.release()}
                }
            } finally {subscriptionBusy=false;withContext(NonCancellable) {access.withLock {syncIdle()}};armSubscriptionAlarm()}
        }
    }
    private fun ensureNotificationChannel(manager:NotificationManager) {
        if(channelReady || Build.VERSION.SDK_INT<26)return
        ZaneRuntime.ensureNotificationChannel(manager)
        channelReady=true
    }
    private fun foregroundEntry(text:String) = synchronized(notificationLock) {
        if(destroyed)return
        val manager=getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        ensureNotificationChannel(manager)
        val title=notificationTitle.ifBlank {"Locus"}
        owner.startForeground(1,buildNotification(title,text,publishedIcon));inForeground=true
        notificationTitle=title;notificationBody=text;notificationText="$title|$text|$publishedIcon"
    }
    /** Status changes always go through startForeground; per-second rate text only re-posts when it actually changed. */
    private fun notification(text:String,rate:Boolean=false,data:AppData=appliedData ?: store.data.value,
        expectedEpoch:Long=notificationEpoch.get()) {
        val group=if(data.bool("showGroupInNotification"))data.groups.firstOrNull { it.id==data.selectedGroupId }?.name.orEmpty() else ""
        val title=if(group.isBlank())"Locus" else "Locus · $group"
        synchronized(notificationLock) {
            if(destroyed || expectedEpoch!=notificationEpoch.get())return
            val icon=publishedIcon
            val key="$title|$text|$icon"
            if((rate && !inForeground) || (inForeground && key==notificationText)) return
            val elapsed=SystemClock.elapsedRealtime()
            if(rate && elapsed-lastRateNotificationMs<MIN_RATE_NOTIFICATION_INTERVAL_MS) return
            val manager=getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            ensureNotificationChannel(manager)
            val built=buildNotification(title,text,icon)
            if(rate){manager.notify(1,built);lastRateNotificationMs=elapsed} else { owner.startForeground(1,built);inForeground=true }
            notificationText=key;notificationTitle=title;notificationBody=text
        }
    }
    private fun readNotificationIcon():Pair<Long,Int> {
        val sequence=notificationIconReads.incrementAndGet()
        return sequence to skinNotificationIcon(store.readSetting("uiSkin",com.zane.zanebox.data.SettingDefaults.value("uiSkin")))
    }
    // Called under the notification monitor. An older read may still publish new status text,
    // but it must reuse the icon already committed by the newer read.
    private fun notificationIconForPublish(read:Pair<Long,Int>):Int {
        if(read.first>publishedIconRead) {publishedIconRead=read.first;publishedIcon=read.second}
        return publishedIcon
    }
    private fun buildNotification(title:String,text:String,icon:Int):android.app.Notification {
        val open=PendingIntent.getActivity(this,0,Intent(this,MainActivity::class.java),PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val stop=PendingIntent.getService(this,1,Intent(this,owner.javaClass).setAction("stop"),PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        return NotificationCompat.Builder(this,NOTIFICATION_CHANNEL_ID).setSmallIcon(icon).setContentTitle(title).setContentText(text).setContentIntent(open).setOngoing(true).setOnlyAlertOnce(true).setBadgeIconType(NotificationCompat.BADGE_ICON_NONE).addAction(0,"断开",stop).build()
    }
    private fun refreshNotificationIcon() {
        val epoch=notificationEpoch.get()
        val iconRead=readNotificationIcon()
        synchronized(notificationLock) {
            if(destroyed || epoch!=notificationEpoch.get())return
            val icon=notificationIconForPublish(iconRead)
            if(!inForeground)return
            val key="$notificationTitle|$notificationBody|$icon"
            if(key==notificationText)return
            owner.startForeground(1,buildNotification(notificationTitle,notificationBody,icon))
            notificationText=key
        }
    }
    private fun foregroundStop() = synchronized(notificationLock) { notificationEpoch.incrementAndGet();inForeground=false;notificationText="";if(Build.VERSION.SDK_INT>=24)owner.stopForeground(Service.STOP_FOREGROUND_REMOVE) else @Suppress("DEPRECATION") owner.stopForeground(true) }
    fun revoke() { dispatch("stop","") }
    fun destroy() {
        synchronized(notificationLock) {if(destroyed)return;notificationEpoch.incrementAndGet();destroyed=true}
        runCatching {unregisterReceiver(wakeReceiver)}
        commands.close();callbacks.kill()
        // Cancellation and synchronous native close may block; neither runs on onDestroy's caller.
        resources.close(
            cancelNative={synchronized(testStateLock) {activeTestBatch=0L};autoTestJob?.cancel();cancelFixedSmartNodeTests();networkRefresh.cancel();stunJob?.cancel();engine.cancelTests();speedHandle.takeIf { it!=0L }?.let { runCatching { SingBoxNative.speedTestCancel(it) } };cancelAutoTestAlarm();cancelSubscriptionAlarm()},
            cleanup={try {access.withLock {cleanupCore()}} catch(e:Exception) {android.util.Log.e("LinksRuntime","runtime cleanup failed",e);throw e}})
    }
    private fun cleanupCore() {
        val data=if(platformReady && ready.isCompleted && !ready.isCancelled)runCatching {store.snapshot()}.getOrNull() else null
        val selections=data?.let {runCatching {readSelections(it)}.getOrDefault(JSONObject())} ?: JSONObject()
        try {
            val remaining=if(platformReady) engine.close() else emptyMap()
            if(data!=null) {recordTraffic(data,remaining,selections);traffic.persistTraffic()}
        } finally {releaseWakeLock();runCatching {platform.close()};store.close()}
    }

    @Synchronized private fun acquireWakeLock() {
        val lock=wakeLock ?: (getSystemService(Context.POWER_SERVICE) as android.os.PowerManager)
            .newWakeLock(android.os.PowerManager.PARTIAL_WAKE_LOCK,"zanebox:proxy")
            .apply {setReferenceCounted(false)}
            .also {wakeLock=it}
        if(!lock.isHeld) lock.acquire(MAX_WAKELOCK_HOLD_MS)
    }
    @Synchronized private fun releaseWakeLock() { wakeLock?.let { if(it.isHeld)it.release() };wakeLock=null }
}
