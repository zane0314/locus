package com.zane.zanebox.core

/** Only this class owns the main native box; test boxes are explicitly separate. */
class SingBoxEngine(private val platform:NativePlatform) {
    private var mainHandle:Long=0L
    var trackedTags:List<String> = emptyList();private set
    var configuredProxyDefault:String="";private set
    private class TestBox(val handle:Long) {
        private var closed=false
        @Synchronized fun close() {
            if(!closed) {
                closed=true
                try { SingBoxNative.boxClose(handle) } finally { SingBoxNative.boxRelease(handle) }
            }
        }
    }
    private val tests=java.util.Collections.synchronizedSet(mutableSetOf<TestBox>())
    fun start(config:String) {
        check(mainHandle==0L)
        val next=SingBoxNative.boxCreate(config,isTest=false)
        try {
            val root=org.json.JSONObject(config)
            trackedTags=com.zane.zanebox.runtime.SamplingPolicy.trackedTags(root)
            val outbounds=root.optJSONArray("outbounds") ?: org.json.JSONArray()
            configuredProxyDefault=(0 until outbounds.length()).map { outbounds.getJSONObject(it) }.firstOrNull { it.optString("tag")=="proxy" && it.optString("type")=="selector" }?.optString("default").orEmpty()
            SingBoxNative.boxSetV2rayStats(next,trackedTags.joinToString("\n"))
            SingBoxNative.boxSetAsMain(next)
            SingBoxNative.boxStart(next)
            com.zane.zanebox.runtime.ChainProbePlan.read(config).flatMap {listOfNotNull(it.front,it.landing)}.forEach {
                check(SingBoxNative.boxSelectGroupOutbound(next,it.tag,it.unavailable)) { "代理链初始阻断无法应用" }
            }
            if(configuredProxyDefault.isNotBlank())check(SingBoxNative.boxSelectOutbound(next,configuredProxyDefault)) { "默认节点无法应用" }
            mainHandle=next
        }
        catch(failure:Throwable) {
            trackedTags=emptyList();configuredProxyDefault=""
            runCatching { SingBoxNative.boxClose(next) }
            runCatching { SingBoxNative.boxRelease(next) }
            platform.closeTun()
            throw failure
        }
    }
    fun close():Map<String,Pair<Long,Long>> {
        val old=mainHandle
        if(old==0L) return emptyMap()
        try {
            SingBoxNative.boxClose(old)
            return trackedTags.associateWith { tag -> SingBoxNative.boxQueryStats(old,tag,"uplink").coerceAtLeast(0) to SingBoxNative.boxQueryStats(old,tag,"downlink").coerceAtLeast(0) }
        } finally {
            runCatching { SingBoxNative.boxRelease(old) }
            mainHandle=0L;trackedTags=emptyList();configuredProxyDefault="";platform.closeTun()
        }
    }
    fun query(tag:String,direction:String):Long = mainHandle.takeIf { it!=0L }?.let { SingBoxNative.boxQueryStats(it,tag,direction) } ?: 0L
    fun select(tag:String):Boolean = mainHandle.takeIf { it!=0L }?.let { SingBoxNative.boxSelectOutbound(it,tag) } ?: false
    /** Switches one named selector group; the home "proxy" selector is never touched. */
    fun selectGroup(groupTag:String,tag:String):Boolean = mainHandle.takeIf { it!=0L }?.let { SingBoxNative.boxSelectGroupOutbound(it,groupTag,tag) } ?: false
    /** Applies this round's delays (0 = failed) to a live URLTest group and returns its new strict choice, or "". */
    fun applyURLTestResults(groupTag:String,results:Map<String,Int>):String =
        mainHandle.takeIf { it!=0L }?.let { SingBoxNative.boxApplyUrlTestResults(it,groupTag,results.entries.joinToString("\n") { e -> "${e.key}\t${e.value}" },isAuto=false) } ?: ""
    /** Applies auto URLTest delays using the group's configured tolerance, returning the active tag or "". */
    fun applyAutoURLTestResults(groupTag:String,results:Map<String,Int>):String =
        mainHandle.takeIf { it!=0L }?.let { SingBoxNative.boxApplyUrlTestResults(it,groupTag,results.entries.joinToString("\n") { e -> "${e.key}\t${e.value}" },isAuto=true) } ?: ""
    fun urlTestTouch(groupTag:String) { mainHandle.takeIf { it!=0L }?.let { SingBoxNative.boxUrlTestTouch(it,groupTag) } }
    fun urlTestDueIn(groupTag:String):Long = mainHandle.takeIf { it!=0L }?.let { SingBoxNative.boxUrlTestDueIn(it,groupTag) } ?: -1L
    fun urlTestInFlight(groupTag:String):Boolean = mainHandle.takeIf { it!=0L }?.let { SingBoxNative.boxUrlTestInFlight(it,groupTag) } ?: false
    fun urlTestIfDue(groupTag:String,idleLimitMs:Long):Boolean = mainHandle.takeIf { it!=0L }?.let { SingBoxNative.boxUrlTestIfDue(it,groupTag,idleLimitMs) } ?: false
    fun urlTestRoundInfo(groupTag:String):String = mainHandle.takeIf { it!=0L }?.let { SingBoxNative.boxUrlTestRoundInfo(it,groupTag) }.orEmpty()
    fun resetNetwork() = SingBoxNative.resetAllConnections(true)
    fun sleep() { mainHandle.takeIf { it!=0L }?.let { SingBoxNative.boxSleep(it) } }
    fun wake() { mainHandle.takeIf { it!=0L }?.let { SingBoxNative.boxWake(it) } }
    fun validate(config:String) {
        val handle=SingBoxNative.boxCreate(config,isTest=true)
        try { SingBoxNative.boxClose(handle) } finally { SingBoxNative.boxRelease(handle) }
    }
    fun resolvedTestConfig(config:String,url:String,timeout:Int,active:()->Boolean={true}):String {
        if(!config.contains("chain-") || com.zane.zanebox.runtime.ChainProbePlan.read(config).isEmpty())return config
        var resolved=config
        test(config,url,timeout,prepared={ resolved=it },active=active)
        return resolved
    }
    fun test(config:String,url:String,timeout:Int,prepared:(String)->Unit={},frontDelays:MutableMap<String,Int>?=null,singleAttempt:Boolean=false,active:()->Boolean={true}):Int {
        if(!active())throw kotlinx.coroutines.CancellationException("测速已取消")
        fun runUrlTest(targetHandle:Long):Int = if(singleAttempt) {
            SingBoxNative.urlTestSingle(targetHandle,url,timeout)
        } else {
            val detail=SingBoxNative.urlTestDetail(targetHandle,url,timeout)
            if(detail.fallback) android.util.Log.i("LinksUrlTest","fallback=true link=${detail.link} latency=${detail.latency}")
            detail.latency
        }
        val plans=if(config.contains("chain-")) com.zane.zanebox.runtime.ChainProbePlan.read(config) else emptyList()
        if(plans.isEmpty()) {
            val owned=TestBox(SingBoxNative.boxCreate(config,isTest=true))
            tests.add(owned)
            return try {
                if(!active())throw kotlinx.coroutines.CancellationException("测速已取消")
                SingBoxNative.boxStart(owned.handle)
                if(!active())throw kotlinx.coroutines.CancellationException("测速已取消")
                prepared(config)
                runUrlTest(owned.handle)
            } finally { try {runCatching {owned.close()}} finally {tests.remove(owned)} }
        }
        val root=org.json.JSONObject(config)
        val frontKeys=if(frontDelays!=null)com.zane.zanebox.runtime.chainProbeKeys(config)else emptyMap()
        val outbounds=root.optJSONArray("outbounds") ?: org.json.JSONArray()
        val proxy=(0 until outbounds.length()).map { outbounds.getJSONObject(it) }.firstOrNull { it.optString("tag")=="proxy" && it.optString("type")=="selector" }
        val original=proxy?.optString("default").orEmpty()
        check(proxy!=null && original.isNotBlank()) { "代理链测速缺少默认选择器" }
        root.getJSONObject("route").put("final","proxy")
        val members=proxy.getJSONArray("outbounds")
        plans.flatMap { listOfNotNull(it.front,it.landing).flatMap { p->p.candidates } }.distinct().forEach { members.put(it) }
        val owned=TestBox(SingBoxNative.boxCreate(root.toString(),isTest=true))
        tests.add(owned)
        return try {
            if(!active())throw kotlinx.coroutines.CancellationException("测速已取消")
            SingBoxNative.boxStart(owned.handle)
            if(!active())throw kotlinx.coroutines.CancellationException("测速已取消")
            for(plan in plans) {
                for(probe in listOfNotNull(plan.front,plan.landing)) {
                    val winner=com.zane.zanebox.runtime.chooseChainProbe(probe,{ tag->
                        check(SingBoxNative.boxSelectOutbound(owned.handle,tag)) { "代理链测速候选无法选择" }
                        fun measure()=try { runUrlTest(owned.handle) } catch(e:Exception) { if(!active())throw kotlinx.coroutines.CancellationException("测速已取消");-1 }
                        if(probe==plan.front && frontDelays!=null) synchronized(frontDelays) {
                            frontDelays.getOrPut(frontKeys.getValue(tag)) { measure() }
                        } else measure()
                    },{group,tag->SingBoxNative.boxSelectGroupOutbound(owned.handle,group,tag)},active)
                    if(winner==probe.unavailable)throw IllegalStateException("代理链候选全部不可用")
                    (0 until outbounds.length()).map { outbounds.getJSONObject(it) }.first { it.optString("tag")==probe.tag }.put("default",winner)
                }
            }
            check(SingBoxNative.boxSelectOutbound(owned.handle,original)) { "代理链测速默认节点无法恢复" }
            prepared(root.toString())
            runUrlTest(owned.handle)
        } finally { try {runCatching {owned.close()}} finally {tests.remove(owned)} }
    }
    fun cancelTests() { val snapshot=synchronized(tests) { tests.toList() };snapshot.forEach { runCatching { it.close() } } }
}
