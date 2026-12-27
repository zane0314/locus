package com.zane.zanebox.core

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.VpnService
import android.os.Build
import android.os.ParcelFileDescriptor
import android.system.OsConstants
import androidx.annotation.Keep
import org.json.JSONArray
import org.json.JSONObject
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface as JavaNetworkInterface
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

internal fun shouldIncludePlatformInterface(name: String, isLoopback: Boolean): Boolean {
    if (isLoopback || name.isBlank()) return false
    if (name.equals("lo", ignoreCase = true)) return false
    if (name.equals("tun", ignoreCase = true)) return false
    if (name.length > 3 && name.startsWith("tun", ignoreCase = true) && name.substring(3).all { it.isDigit() }) {
        return false
    }
    return true
}

/**
 * Extracts only stable routing/DNS identity fields so transient Android IPv6 RA lifetime
 * churn in LinkProperties.toString() does not trigger redundant JNI interface refreshes.
 */
internal fun buildStableNetworkKey(
    networkHandle: Long?,
    interfaceName: String,
    interfaceIndex: Int,
    addresses: Collection<String>,
    dnsServers: Collection<String>,
    notMetered: Boolean,
    validated: Boolean,
    isWifi: Boolean,
): String {
    val addrSig = addresses
        .asSequence()
        .map { it.substringBefore('%').trim() }
        .filter { it.isNotEmpty() && !it.startsWith("fe80:", ignoreCase = true) }
        .distinct()
        .sorted()
        .joinToString(",")
    val dnsSig = dnsServers
        .asSequence()
        .map { it.substringBefore('%').trim() }
        .filter { it.isNotEmpty() }
        .distinct()
        .sorted()
        .joinToString(",")
    return "${networkHandle ?: 0L}|$interfaceName|$interfaceIndex|$addrSig|$dnsSig|$notMetered|$validated|$isWifi"
}

@Keep
class NativePlatform(
    private val context:Context,
    private val vpn:VpnService?,
    private val selector:(String,String)->Unit,
) : SingBoxPlatformBridge {
    @Volatile var onNetworkChanged:(String,Boolean)->Unit={ _, _ -> }
    private val cm=context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
    @Volatile var tun:ParcelFileDescriptor?=null
    /** Android defaults VPN networks to metered on API 29+; the original app exposed this as meteredNetwork (default off). */
    @Volatile var metered:Boolean=false
    @Volatile var httpProxyPort:Int=0
    @Volatile var httpProxyBypass:List<String> = emptyList()
    @Volatile private var underlying:Network?=null
    private val available=ConcurrentHashMap<Network,LinkProperties>()
    private val capabilitiesCache=ConcurrentHashMap<Network,NetworkCapabilities>()
    private val monitors=ConcurrentHashMap<Long,Long>()
    private val tokens=AtomicLong()
    private val lifecycleLock=Any()
    private var networkRegistered=false
    private var receiverRegistered=false
    private var registered=false
    private var networkCallbackThread:android.os.HandlerThread?=null
    @Volatile private var networkCallbackHandler:android.os.Handler?=null
    private val selectNetworkRunnable=Runnable { selectNetwork() }
    private var lastNetwork=""
    @Volatile private var lastValidatedSignature=""
    private val uidPackages=android.util.LruCache<Int,String>(256)
    private val packageReceiver=object:android.content.BroadcastReceiver() {
        override fun onReceive(context:Context,intent:android.content.Intent) {synchronized(uidPackages){uidPackages.evictAll()}}
    }
    private fun pickBestAvailableNetwork(preferred:Network?=underlying):Network? {
        val validCandidates=available.keys.mapNotNull { network ->
            val liveCaps=cm.getNetworkCapabilities(network)
            val usable=liveCaps!=null &&
                liveCaps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                liveCaps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
            if(!usable) { available.remove(network);capabilitiesCache.remove(network);null }
            else network to (capabilitiesCache[network] ?: liveCaps)
        }
        return validCandidates.sortedWith(
            compareByDescending<Pair<Network,NetworkCapabilities>> { it.second.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) }
                .thenByDescending { it.second.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) }
                .thenByDescending { preferred!=null && it.first==preferred }
                .thenBy { it.first.networkHandle }
        ).firstOrNull()?.first
    }
    private fun scheduleSelectNetwork(immediate:Boolean) {
        val handler=networkCallbackHandler
        if(handler==null) {
            selectNetwork()
            return
        }
        handler.removeCallbacks(selectNetworkRunnable)
        if(immediate) handler.post(selectNetworkRunnable)
        else handler.postDelayed(selectNetworkRunnable,150L)
    }
    private val callback=object:ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network:Network) {
            cm.getLinkProperties(network)?.let { available[network]=it }
            cm.getNetworkCapabilities(network)?.let { capabilitiesCache[network]=it }
            // Never let a newly available secondary/unvalidated network unconditionally preempt the active one.
            scheduleSelectNetwork(immediate = underlying == null)
        }
        override fun onLost(network:Network) {
            available.remove(network)
            capabilitiesCache.remove(network)
            val lostActive = underlying == network
            if(lostActive) underlying = pickBestAvailableNetwork(null)
            scheduleSelectNetwork(immediate = lostActive)
        }
        override fun onLinkPropertiesChanged(network:Network,properties:LinkProperties) {
            available[network]=properties
            scheduleSelectNetwork(immediate = false)
        }
        override fun onCapabilitiesChanged(network:Network,capabilities:NetworkCapabilities) {
            capabilitiesCache[network]=capabilities
            scheduleSelectNetwork(immediate = false)
        }
    }
    fun currentNetworkSignature():String = lastValidatedSignature
    fun initialize() = synchronized(lifecycleLock) {
        if(registered) return
        SingBoxNative.ensureLoaded(context)
        @Suppress("DEPRECATION")
        cm.allNetworks.filter { n -> cm.getNetworkCapabilities(n)?.let { it.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN) && it.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) && it.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_RESTRICTED) }==true }.forEach { n -> cm.getLinkProperties(n)?.let { available[n]=it } }
        underlying=cm.activeNetwork?.takeIf { available.containsKey(it) }
            ?: pickBestAvailableNetwork(null)
        selectNetwork()
        val request=NetworkRequest.Builder().addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET).addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN).build()
        val cbThread=android.os.HandlerThread("LocusNetworkCallback").apply { start() }
        val cbHandler=android.os.Handler(cbThread.looper)
        networkCallbackHandler=cbHandler
        try {
            if(Build.VERSION.SDK_INT>=31)cm.registerBestMatchingNetworkCallback(request,callback,cbHandler)
            else cm.requestNetwork(request,callback)
            networkCallbackThread=cbThread
            networkRegistered=true
            androidx.core.content.ContextCompat.registerReceiver(context,packageReceiver,android.content.IntentFilter().apply {
                addAction(android.content.Intent.ACTION_PACKAGE_ADDED);addAction(android.content.Intent.ACTION_PACKAGE_REMOVED);addAction(android.content.Intent.ACTION_PACKAGE_REPLACED);addDataScheme("package")
            },androidx.core.content.ContextCompat.RECEIVER_NOT_EXPORTED)
            receiverRegistered=true
            val assets=java.io.File(context.filesDir,"core-assets").also { it.mkdirs() }
            SingBoxNative.initPlatform(context.packageName+":bg",context.cacheDir.absolutePath,assets.absolutePath+"/",assets.absolutePath+"/",2048,true,this)
            registered=true
        } catch(t:Throwable) {
            if(receiverRegistered) { runCatching { context.unregisterReceiver(packageReceiver) };receiverRegistered=false }
            if(networkRegistered) { runCatching { cm.unregisterNetworkCallback(callback) };networkRegistered=false }
            cbHandler.removeCallbacks(selectNetworkRunnable)
            if(networkCallbackHandler===cbHandler) networkCallbackHandler=null
            cbThread.quitSafely()
            if(networkCallbackThread===cbThread) networkCallbackThread=null
            registered=false
            throw t
        }
    }
    @Synchronized private fun selectNetwork() {
        val active=pickBestAvailableNetwork(underlying).also { underlying=it }
        val props=active?.let { available[it] }
        val name=props?.interfaceName.orEmpty()
        val index=if(name.isBlank()) -1 else runCatching { JavaNetworkInterface.getByName(name)?.index ?: -1 }.getOrDefault(-1)
        val caps=active?.let { network -> capabilitiesCache[network] ?: cm.getNetworkCapabilities(network) }
        val validated=caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)==true
        val notMetered=caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)==true
        val isWifi=caps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)==true
        val addrs=props?.linkAddresses?.mapNotNull { it.address?.hostAddress }.orEmpty()
        val dnsList=props?.dnsServers?.mapNotNull { it.hostAddress }.orEmpty()
        val dnsSig=dnsList.distinct().sorted().joinToString(",")
        val netSig=if(active!=null && validated && name.isNotBlank()) "${active.networkHandle}|$name|$dnsSig" else ""
        val key=buildStableNetworkKey(
            networkHandle=active?.networkHandle,
            interfaceName=name,
            interfaceIndex=index,
            addresses=addrs,
            dnsServers=dnsList,
            notMetered=notMetered,
            validated=validated,
            isWifi=isWifi,
        )
        if(key==lastNetwork)return
        lastNetwork=key
        vpn?.setUnderlyingNetworks(active?.let { arrayOf(it) })
        if(com.zane.zanebox.BuildConfig.DEBUG) android.util.Log.d("LinksNetwork","default interface updated: $name/$index validated=$validated")
        monitors.values.forEach { monitorId -> runCatching { SingBoxNative.updateDefaultInterface(monitorId,name,index) } }
        if(registered && netSig!=lastValidatedSignature) {
            lastValidatedSignature=netSig
            runCatching { onNetworkChanged(netSig,validated && netSig.isNotBlank()) }
        } else if(!registered && netSig.isNotBlank()) {
            lastValidatedSignature=netSig
        }
    }
    fun autoDetectInterfaceControl(fd:Int) {
        if(tun!=null) check(vpn?.protect(fd)==true) { "代理套接字保护失败" }
        underlying?.let { network -> runCatching { ParcelFileDescriptor.fromFd(fd).use { network.bindSocket(it.fileDescriptor) } } }
    }
    @Keep override fun protectFd(fd:Int) = autoDetectInterfaceControl(fd)
    @Keep override fun useProcFS():Boolean = Build.VERSION.SDK_INT<29
    @Keep override fun findConnectionOwner(ipProtocol:Int,sourceAddressUtf8:ByteArray,sourcePort:Int,destinationAddressUtf8:ByteArray,destinationPort:Int):Int {
        if(Build.VERSION.SDK_INT<29) return -1
        val src=sourceAddressUtf8.toString(Charsets.UTF_8)
        val dst=destinationAddressUtf8.toString(Charsets.UTF_8)
        return cm.getConnectionOwnerUid(ipProtocol,InetSocketAddress(InetAddress.getByName(src),sourcePort),InetSocketAddress(InetAddress.getByName(dst),destinationPort))
    }
    @Keep override fun packageNameByUid(uid:Int):ByteArray {
        val result=synchronized(uidPackages) {uidPackages.get(uid) ?: context.packageManager.getPackagesForUid(uid)?.filter { it.isNotBlank() }?.distinct()?.joinToString("\n").orEmpty().also {uidPackages.put(uid,it)}}
        return result.toByteArray(Charsets.UTF_8)
    }
    @Keep override fun uidByPackageName(packageNameUtf8:ByteArray):Int {
        val pkg=packageNameUtf8.toString(Charsets.UTF_8)
        return if(Build.VERSION.SDK_INT>=24) context.packageManager.getPackageUid(pkg,0) else context.packageManager.getApplicationInfo(pkg,0).uid
    }
    @Keep override fun wifiState():ByteArray = runCatching {
        @Suppress("DEPRECATION") val info=(context.applicationContext.getSystemService(Context.WIFI_SERVICE) as android.net.wifi.WifiManager).connectionInfo
        val ssid=info.ssid.orEmpty().trim('"').takeUnless { it=="<unknown ssid>" }.orEmpty()
        (ssid+","+info.bssid.orEmpty()).toByteArray(Charsets.UTF_8)
    }.getOrDefault(",".toByteArray(Charsets.UTF_8))
    @Keep override fun useOfficialAssets():Boolean = false
    @Keep override fun onProxySelected(selectorTagUtf8:ByteArray,tagUtf8:ByteArray) {
        selector(selectorTagUtf8.toString(Charsets.UTF_8),tagUtf8.toString(Charsets.UTF_8))
    }
    @Keep override fun openTun(tunOptionsUtf8:ByteArray,platformOptionsUtf8:ByteArray):Int {
        val singTunOptionsJson=tunOptionsUtf8.toString(Charsets.UTF_8)
        if(com.zane.zanebox.BuildConfig.DEBUG)java.io.File(context.cacheDir,"tun-options.json").writeText(singTunOptionsJson)
        val o=JSONObject(singTunOptionsJson)
        val builder=checkNotNull(vpn) { "仅代理模式没有VPN接口" }.Builder().setSession("Links").setMtu(o.optInt("MTU",9000))
        fun strings(key:String):List<String> { val a=o.optJSONArray(key) ?: return emptyList();return (0 until a.length()).map { a.getString(it) } }
        fun prefix(value:String,add:(String,Int)->Unit) { val parts=value.split('/');require(parts.size==2);add(parts[0],parts[1].toInt()) }
        strings("Inet4Address").forEach { prefix(it,builder::addAddress) }
        strings("Inet6Address").forEach { prefix(it,builder::addAddress) }
        val v4=strings("Inet4RouteAddress").ifEmpty { listOf("0.0.0.0/0") };val v6=strings("Inet6RouteAddress").ifEmpty { listOf("::/0") }
        val exclude4=strings("Inet4RouteExcludeAddress");val exclude6=strings("Inet6RouteExcludeAddress")
        val dnsServers=strings("DNSAddress").ifEmpty { listOf("172.19.0.2") }
        if(o.optBoolean("AutoRoute",true)) {
            val legacyExclude=Build.VERSION.SDK_INT<33
            (if(legacyExclude && exclude4.isNotEmpty()) RouteMath.subtract(v4,exclude4) else v4).forEach { prefix(it,builder::addRoute) }
            if(strings("Inet6Address").isNotEmpty()) (if(legacyExclude && exclude6.isNotEmpty()) RouteMath.subtract(v6,exclude6) else v6).forEach { prefix(it,builder::addRoute) }
            if(legacyExclude && (exclude4.isNotEmpty() || exclude6.isNotEmpty())) dnsServers.forEach { server -> builder.addRoute(server,if(server.contains(':')) 128 else 32) }
        }
        dnsServers.forEach { builder.addDnsServer(it) }
        if(Build.VERSION.SDK_INT>=29) builder.setMetered(metered)
        if(Build.VERSION.SDK_INT>=29 && httpProxyPort>0) builder.setHttpProxy(android.net.ProxyInfo.buildDirectProxy("127.0.0.1",httpProxyPort,httpProxyBypass))
        val included=strings("IncludePackage")
        if(included.isNotEmpty())(included+context.packageName).distinct().forEach { builder.addAllowedApplication(it) }
        strings("ExcludePackage").filterNot { it==context.packageName }.forEach { builder.addDisallowedApplication(it) }
        if(Build.VERSION.SDK_INT>=33) {
            (strings("Inet4RouteExcludeAddress")+strings("Inet6RouteExcludeAddress")).forEach { value -> val p=value.split('/');builder.excludeRoute(android.net.IpPrefix(InetAddress.getByName(p[0]),p[1].toInt())) }
        }
        builder.setBlocking(false)
        val next=builder.establish() ?: error("VPN接口创建失败，请重新授权")
        tun?.close();tun=next
        return next.fd
    }
    fun closeTun() { tun?.close();tun=null }
    fun close() = synchronized(lifecycleLock) {
        closeTun();monitors.clear()
        if(networkRegistered) { runCatching { cm.unregisterNetworkCallback(callback) };networkRegistered=false }
        if(receiverRegistered) { runCatching { context.unregisterReceiver(packageReceiver) };receiverRegistered=false }
        synchronized(uidPackages){uidPackages.evictAll()}
        registered=false
        networkCallbackHandler?.removeCallbacks(selectNetworkRunnable);networkCallbackHandler=null
        networkCallbackThread?.quitSafely();networkCallbackThread=null
    }
    @Keep override fun startDefaultInterfaceMonitor(monitorId:Long):Long {
        monitors[monitorId]=monitorId
        val name=underlying?.let {available[it]?.interfaceName}.orEmpty()
        val index=if(name.isBlank())-1 else runCatching {JavaNetworkInterface.getByName(name)?.index ?: -1}.getOrDefault(-1)
        SingBoxNative.updateDefaultInterface(monitorId,name,index)
        return monitorId
    }
    @Keep override fun closeDefaultInterfaceMonitor(token:Long) { monitors.remove(token) }
    @Keep override fun getInterfacesJson():ByteArray {
        val arr=JSONArray()
        JavaNetworkInterface.getNetworkInterfaces()?.toList().orEmpty().forEach { j ->
            runCatching {
                val ifName = j.name.orEmpty()
                if (!shouldIncludePlatformInterface(ifName, j.isLoopback)) return@runCatching
                val props=available.values.firstOrNull { it.interfaceName==ifName }
                val network=available.entries.firstOrNull { it.value.interfaceName==ifName }?.key
                val caps=network?.let { cm.getNetworkCapabilities(it) }
                val flags=(if(j.isUp) OsConstants.IFF_UP or OsConstants.IFF_RUNNING else 0) or
                    (if(j.isLoopback) OsConstants.IFF_LOOPBACK else 0) or
                    (if(j.isPointToPoint) OsConstants.IFF_POINTOPOINT else 0) or
                    (if(j.supportsMulticast()) OsConstants.IFF_MULTICAST else 0)
                val type=when {
                    caps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)==true -> SingBoxNative.INTERFACE_TYPE_WIFI
                    caps?.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)==true -> SingBoxNative.INTERFACE_TYPE_CELLULAR
                    caps?.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)==true -> SingBoxNative.INTERFACE_TYPE_ETHERNET
                    else -> SingBoxNative.INTERFACE_TYPE_OTHER
                }
                val addrs=JSONArray()
                j.interfaceAddresses.mapNotNull { ia -> ia.address?.hostAddress?.substringBefore('%')?.let { "$it/${ia.networkPrefixLength}" } }.forEach { addrs.put(it) }
                val dns=JSONArray()
                props?.dnsServers?.mapNotNull { it.hostAddress }.orEmpty().forEach { dns.put(it) }
                arr.put(
                    JSONObject()
                        .put("name",j.name)
                        .put("index",j.index)
                        .put("mtu",runCatching { j.mtu }.getOrDefault(1500))
                        .put("flags",flags)
                        .put("type",type)
                        .put("metered",caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)!=true)
                        .put("addresses",addrs)
                        .put("dnsServers",dns)
                )
            }
        }
        return arr.toString().toByteArray(Charsets.UTF_8)
    }
    @Keep override fun localDnsRaw():Boolean = Build.VERSION.SDK_INT>=29
    @Keep override fun localDnsNetworkHandle():Long = if(Build.VERSION.SDK_INT>=23) underlying?.networkHandle ?: 0L else 0L
    @Keep override fun localDnsLookup(networkUtf8:ByteArray,domainUtf8:ByteArray):ByteArray {
        val network=networkUtf8.toString(Charsets.UTF_8)
        val domain=domainUtf8.toString(Charsets.UTF_8)
        val addresses=underlying?.getAllByName(domain) ?: InetAddress.getAllByName(domain)
        val joined=addresses.filter { (network!="ip4" || it is java.net.Inet4Address)&&(network!="ip6" || it is java.net.Inet6Address) }
            .mapNotNull { it.hostAddress?.substringBefore('%') }
            .joinToString("\n")
        return joined.toByteArray(Charsets.UTF_8)
    }
    @Keep override fun subDnsProtect(queryId:Long,fd:Int) {
        SingBoxNative.dispatchSubDnsProtect(queryId,fd)
    }
}
