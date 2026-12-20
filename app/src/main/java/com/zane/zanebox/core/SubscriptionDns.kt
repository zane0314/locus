package com.zane.zanebox.core

import android.content.Context
import android.net.ConnectivityManager
import android.net.DnsResolver
import android.net.Network
import android.net.NetworkCapabilities
import android.os.CancellationSignal
import android.os.ParcelFileDescriptor
import com.zane.zanebox.ZaneApplication
import com.zane.zanebox.data.AppData
import com.zane.zanebox.runtime.ServiceClient
import com.zane.zanebox.subscription.SubscriptionDnsOptions
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import java.net.InetAddress
import java.util.concurrent.Executor
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Subscription node resolution stays on its specified resolver and the physical network.
 *
 * Hard invariant (anti-SIGBUS): when running in the main UI process (`ZaneApplication.mainProcess`),
 * non-`local` custom DNS queries are delegated over Binder to `:bg` so the UI process NEVER
 * loads `liblocus_singbox.so`.
 */
object SubscriptionDns {
    suspend fun lookup(context:Context,host:String,resolver:String,data:AppData):List<String> = withTimeoutOrNull(10000) {
        val cm=context.getSystemService(ConnectivityManager::class.java)
        @Suppress("DEPRECATION")
        val networks=cm.allNetworks.filter { network -> cm.getNetworkCapabilities(network)?.let { it.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) && !it.hasTransport(NetworkCapabilities.TRANSPORT_VPN) }==true }
        val network=networks.firstOrNull { cm.getNetworkCapabilities(it)?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)==true } ?: networks.firstOrNull()
        if(resolver.isBlank() || resolver=="local")return@withTimeoutOrNull systemLookup(network,host)
        if(ZaneApplication.mainProcess) {
            return@withTimeoutOrNull ServiceClient.resolveSubscriptionDns(context,host,resolver)
        }
        return@withTimeoutOrNull lookupInBgProcess(context,host,resolver,data,network)
    } ?: throw IllegalArgumentException("节点 DNS 解析超时")

    internal suspend fun lookupInBgProcess(
        context:Context,
        host:String,
        resolver:String,
        data:AppData,
        network:Network?=null,
    ):List<String> {
        val cm=context.getSystemService(ConnectivityManager::class.java)
        @Suppress("DEPRECATION")
        val resolvedNet=network ?: cm.allNetworks.filter { n -> cm.getNetworkCapabilities(n)?.let { it.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) && !it.hasTransport(NetworkCapabilities.TRANSPORT_VPN) }==true }
            .let { list -> list.firstOrNull { cm.getNetworkCapabilities(it)?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)==true } ?: list.firstOrNull() }
        requireNotNull(resolvedNet) { "指定节点 DNS 没有可用的物理网络" }
        SingBoxNative.ensureLoaded(context)
        val queryHandle=SingBoxNative.subDnsCreate(java.io.File(context.noBackupFilesDir,"protect_path").absolutePath)
        SingBoxNative.registerSubDnsProtector(queryHandle) { fd ->
            ParcelFileDescriptor.fromFd(fd).use { resolvedNet.bindSocket(it.fileDescriptor) }
        }
        try {
            val nodeStrategy=if(!data.ipv6Enabled())"ipv4_only" else data.setting("dnsStrategyServer",data.setting("domainStrategy"))
            val directStrategy=if(!data.ipv6Enabled())"ipv4_only" else data.setting("dnsStrategyDirect",data.resolvedIpv6Mode())
            val directResolver=data.setting("dnsDirect","local")
            val server=SubscriptionDnsOptions.server(resolver,"subscription-query")
            val resolverHost=server.getString("server")
            val addresses=if(!server.has("domain_resolver"))listOf(resolverHost) else if(directResolver=="local" || directResolver.isBlank())family(systemLookup(resolvedNet,resolverHost),directStrategy) else {
                val direct=SubscriptionDnsOptions.server(directResolver,"bootstrap")
                val bootstrap=if(direct.has("domain_resolver"))family(systemLookup(resolvedNet,direct.getString("server")),directStrategy) else listOf(direct.getString("server"))
                nativeLookup(queryHandle,SubscriptionDnsOptions.bootstrapped(direct,bootstrap.first()).toString(),resolverHost,directStrategy)
            }
            require(addresses.isNotEmpty()) { "指定节点 DNS 服务器域名没有解析结果" }
            var failure:Exception?=null
            for(address in addresses) {
                try { return nativeLookup(queryHandle,SubscriptionDnsOptions.bootstrapped(server,address).toString(),host,nodeStrategy) }
                catch(e:CancellationException) { throw e }
                catch(e:Exception) { failure=e }
            }
            throw failure ?: IllegalArgumentException("指定节点 DNS 解析失败")
        } finally {
            SingBoxNative.unregisterSubDnsProtector(queryHandle)
            SingBoxNative.subDnsCancel(queryHandle)
        }
    }

    private fun family(addresses:List<String>,strategy:String):List<String> {
        val allowed=addresses.filter { (strategy!="ipv4_only" || !it.contains(':')) && (strategy!="ipv6_only" || it.contains(':')) }
        return if(strategy=="prefer_ipv6")allowed.sortedBy { !it.contains(':') } else allowed.sortedBy { it.contains(':') }
    }
    private suspend fun systemLookup(network:Network?,host:String):List<String> = suspendCancellableCoroutine { continuation ->
        val signal=CancellationSignal()
        continuation.invokeOnCancellation { signal.cancel() }
        DnsResolver.getInstance().query(network,host,DnsResolver.FLAG_EMPTY,Executor { it.run() },signal,object:DnsResolver.Callback<List<InetAddress>> {
            override fun onAnswer(answer:List<InetAddress>,rcode:Int) { continuation.resume(answer.mapNotNull { it.hostAddress?.substringBefore('%') }) }
            override fun onError(error:DnsResolver.DnsException) { continuation.resumeWithException(error) }
        })
    }
    private suspend fun nativeLookup(queryHandle:Long,server:String,host:String,strategy:String):List<String> = coroutineScope {
        suspendCancellableCoroutine { continuation ->
            continuation.invokeOnCancellation { SingBoxNative.subDnsCancel(queryHandle) }
            launch(Dispatchers.IO) {
                try { continuation.resume(SingBoxNative.subDnsLookup(queryHandle,server,host,strategy).lineSequence().filter { it.isNotBlank() }.toList()) }
                catch(e:Exception) { continuation.resumeWithException(e) }
            }
        }
    }
}
