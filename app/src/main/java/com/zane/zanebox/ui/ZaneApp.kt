@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class,androidx.compose.ui.ExperimentalComposeUiApi::class,androidx.compose.foundation.ExperimentalFoundationApi::class)
package com.zane.zanebox.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.animation.core.spring
import androidx.compose.ui.graphics.luminance
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.drop
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.res.painterResource
import com.zane.zanebox.R
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTagsAsResourceId
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.zane.zanebox.data.*
import com.zane.zanebox.config.*
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChangedBy
import com.zane.zanebox.runtime.RuntimeSnapshot
import org.json.JSONObject

internal data class TextEditor(val title:String,val fields:List<Pair<String,String>>,val save:(List<String>)->Unit)
internal fun homeRuntimeSnapshots(source:Flow<RuntimeSnapshot>)=source.distinctUntilChangedBy {listOf(it.state,it.generation,it.error,it.pendingManual)}

@Composable fun ZaneApp(vm:AppViewModel) {
    val storeSnap by vm.snapshotState.collectAsStateWithLifecycle()
    val savedData=storeSnap.data
    val structuralRev=storeSnap.structuralRevision
    val pendingSkin by vm.pendingUiSkin.collectAsStateWithLifecycle()
    val data=remember(savedData,pendingSkin) {
        pendingSkin?.let {savedData.copy(settings=savedData.settings+("uiSkin" to it))} ?: savedData
    }
    val runtime by remember(vm){homeRuntimeSnapshots(vm.service.snapshot)}.collectAsStateWithLifecycle(initialValue=remember(vm){vm.service.snapshot.value})
    val autoNodeId by vm.service.autoNodeId.collectAsStateWithLifecycle()
    val busy by vm.busy.collectAsStateWithLifecycle()
    val coreStatuses by vm.extraCoreStatuses.collectAsStateWithLifecycle()
    val coreUpdateReminder by vm.coreUpdateReminder.collectAsStateWithLifecycle()
    var downloadCoreKind by remember { mutableStateOf<String?>(null) }
    val pending by vm.pendingImport.collectAsStateWithLifecycle()
    val importing by vm.importing.collectAsStateWithLifecycle()
    var page by rememberSaveable { mutableIntStateOf(0) }
    var subpage by rememberSaveable { mutableStateOf("") }
    var search by rememberSaveable { mutableStateOf("") }
    var searching by rememberSaveable { mutableStateOf(false) }
    var editor by remember { mutableStateOf<TextEditor?>(null) }
    var confirm by remember { mutableStateOf<Pair<String,()->Unit>?>(null) }
    var editorSaveError by remember{mutableStateOf("")}
    var editorSaving by remember{mutableStateOf(false)}
    var backupScope by remember{mutableStateOf(com.zane.zanebox.backup.BackupScope())}
    var info by remember{mutableStateOf<Node?>(null)}
    var initialProtocol by remember { mutableStateOf("vless") }
    var chainsOpen by remember{mutableStateOf(false)}
    var chainNode by remember{mutableStateOf<Node?>(null)}
    var chainGroup by remember{mutableStateOf<Group?>(null)}
    var menuGroupId by remember { mutableStateOf<Long?>(null) }
    var nodeEdit by remember { mutableStateOf(false) };var editNode by remember { mutableStateOf<Node?>(null) }
    var groupEdit by remember { mutableStateOf(false) };var editGroup by remember { mutableStateOf<Group?>(null) }
    var ruleEdit by remember { mutableStateOf(false) };var editRule by remember { mutableStateOf<RouteRule?>(null) }
    var mergeEdit by remember { mutableStateOf(false) };var editMerge by remember { mutableStateOf<MergeGroup?>(null) }
    var subscriptionOptions by remember { mutableStateOf<Group?>(null) }
    var qr by remember { mutableStateOf<String?>(null) }
    var exportGroup by remember { mutableStateOf<Long?>(null) }
    var speedNode by remember { mutableStateOf<Long?>(null) }
    var selector by remember { mutableStateOf(false) }
    var dirty by rememberSaveable { mutableStateOf(false) }
    var selectingNodes by remember { mutableStateOf(false) }
    var selectedNodes by remember { mutableStateOf(emptySet<Long>()) }
    val language=resolveUiLanguage(data.setting("appLanguage"),java.util.Locale.getDefault().toLanguageTag())
    fun t(source:String,vararg args:Any?)=translateText(source,language,*args)
    val snackbar=remember { SnackbarHostState() }
    val subpageLists=remember{mutableMapOf<String,androidx.compose.foundation.lazy.LazyListState>()}
    val context=LocalContext.current
    LaunchedEffect(vm,language) {
        vm.message.filter { it.isNotBlank() }.collectLatest { message ->
            vm.message.compareAndSet(message,"")
            if(message.contains("应用修改"))dirty=true
            val accessibility=context.getSystemService(Context.ACCESSIBILITY_SERVICE) as android.view.accessibility.AccessibilityManager
            val timeout=if(android.os.Build.VERSION.SDK_INT>=29)accessibility.getRecommendedTimeoutMillis(1000,android.view.accessibility.AccessibilityManager.FLAG_CONTENT_TEXT).toLong() else 1000L
            kotlinx.coroutines.withTimeoutOrNull(timeout) { snackbar.showSnackbar(t(message),duration=SnackbarDuration.Indefinite) }
        }
    }
    LaunchedEffect(data.setting("hideFromRecentApps")) {
        (context.getSystemService(Context.ACTIVITY_SERVICE) as android.app.ActivityManager).appTasks.forEach{runCatching{it.setExcludeFromRecents(data.bool("hideFromRecentApps"))}}
    }
    LaunchedEffect(vm,savedData.setting("uiSkin")) { vm.reconcileUiSkin() }
    LaunchedEffect(vm,pendingSkin,savedData.setting("uiSkin")) {
        // Retire the preview only once this composition has received the saved skin.
        if(pendingSkin!=null && pendingSkin==resolvedUiSkin(savedData.setting("uiSkin")))vm.pendingUiSkin.compareAndSet(pendingSkin,null)
    }
    LaunchedEffect(runtime.generation,runtime.state,runtime.pendingManual) { if(runtime.state==2)dirty=runtime.pendingManual }
    fun form(title:String,fields:List<Pair<String,String>>,save:(List<String>)->Unit) {editor=TextEditor(title,fields,save)}
    fun share(text:String) {if(text.isBlank()){vm.message.value="没有可分享的内容";return};runCatching{context.startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT,text),"分享节点"))}.onFailure { vm.message.value=it.message ?: "分享失败" }}
    fun copy(text:String) {if(text.isBlank()){vm.message.value="没有可复制的内容";return};(context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).setPrimaryClip(ClipData.newPlainText("locus",text));vm.message.value="已复制"}
    fun showQr(text:String) {if(text.isBlank())vm.message.value="没有可生成二维码的内容" else qr=text}
    fun nodeForm(n:Node?=null,protocol:String="vless") {initialProtocol=protocol;editNode=n;editorSaveError="";nodeEdit=true}
    fun groupForm(g:Group?=null) {editGroup=g;editorSaveError="";groupEdit=true}
    fun ruleForm(r:RouteRule?=null) {editRule=r;editorSaveError="";ruleEdit=true}
    fun mergeForm(m:MergeGroup?=null) {editMerge=m;editorSaveError="";mergeEdit=true}
    val vpn=rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        if(it.resultCode==android.app.Activity.RESULT_OK)vm.service.start() else vm.message.value="VPN 授权未批准"
    }
    fun toggle() {
        if(runtime.state==2 || runtime.state==1)vm.service.stop()
        else if(runtime.state!=3) {
            if(data.nodes.none{n->data.groups.any{it.id==n.groupId && it.enabled}}) {vm.message.value="请先在列表中选择节点";return}
            val permission=if(data.setting("serviceMode")=="vpn")android.net.VpnService.prepare(context) else null
            if(permission==null)vm.service.start() else vpn.launch(permission)
        }
    }
    val scan=rememberLauncherForActivityResult(com.journeyapps.barcodescanner.ScanContract()){it.contents?.let {text->vm.importText(text,data.browseGroupId)}}
    val importFile=rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()){it?.let(vm::readText)}
    val exportFile=rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/plain")){it?.let { uri->vm.export(uri,exportGroup) }}
    fun exportNodes(groupId:Long?) {if(data.nodes.none { groupId==null || it.groupId==groupId }){vm.message.value="没有可导出的节点";return};exportGroup=groupId;exportFile.launch("locus-nodes.txt")}
    val backupFile=rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/zip")){it?.let{uri->vm.backup(uri,backupScope)}}
    val restoreFile=rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()){it?.let(vm::readText)}
    val addActions=listOf("扫码导入" to {scan.launch(com.journeyapps.barcodescanner.ScanOptions().setDesiredBarcodeFormats(com.journeyapps.barcodescanner.ScanOptions.QR_CODE).setPrompt("扫描节点二维码").setBeepEnabled(false))},
        "从剪贴板导入" to {val cb=context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager;vm.importText(cb.primaryClip?.getItemAt(0)?.coerceToText(context)?.toString().orEmpty(),data.browseGroupId)},
        "从文件导入" to {importFile.launch(arrayOf("*/*"))},"手动添加" to {nodeForm()},
        "创建链式代理" to {nodeForm(protocol="chain")},
        "导入文本" to {form("导入文本",listOf("链接 / Base64 / Clash / sing-box" to "")){vm.importText(it[0],data.browseGroupId)}})
    val currentGroup=data.groups.firstOrNull{it.id==data.browseGroupId}
    val enabledIds=remember(data.groups){data.groups.filter{it.enabled}.map{it.id}.toSet()}
    val activeNodes=remember(data.nodes,enabledIds){data.nodes.filter{it.groupId in enabledIds}}
    fun proxyActions(group:Group):List<Pair<String,()->Unit>> =listOf("链式代理" to {chainGroup=group;editorSaveError=""})
    val moreActions:List<Pair<String,()->Unit>> =listOf("链式代理" to {chainsOpen=true})+listOf("更新当前订阅" to {if(currentGroup==null)vm.message.value="请先选择订阅分组" else vm.updateGroup(currentGroup)},
        "测试当前分组延迟" to {vm.service.testNodes(activeNodes.filter{currentGroup==null || it.groupId==currentGroup.id}.map{it.id})},
        "全部更新（全部订阅）" to vm::updateAllGroups,
        "全部测速（全部分组）" to {vm.service.testNodes(data.nodes.filter{n->data.groups.any{it.id==n.groupId && it.enabled}}.map{it.id})},"取消测速" to {vm.service.cancelTests()},
        "默认顺序" to {data.groups.filter{currentGroup==null || it.id==currentGroup.id}.forEach{vm.setting("sort_group_${it.id}","false")}},
        "延迟升序" to {data.groups.filter{currentGroup==null || it.id==currentGroup.id}.forEach{vm.setting("sort_group_${it.id}","true")}},
        "添加订阅" to {groupForm()},"订阅管理" to {subpage="groups"},"跳转分组…" to {selector=true},"导出节点" to {exportNodes(null)})+if(data.bool("showBottomBar"))emptyList() else listOf("设置" to {page=2},"智能分流" to {page=1},"连接 / 断开" to {toggle()})
    val orderedGroups=remember(data.groups){data.groups.sortedBy{it.order}}
    val homeGroupIds=remember(orderedGroups){listOf(0L)+orderedGroups.map{it.id}}
    val pagerGroups=rememberUpdatedState(homeGroupIds)
    val pager=rememberPagerState(initialPage=homeGroupIds.indexOf(data.browseGroupId).coerceAtLeast(0)){pagerGroups.value.size}
    val pageScope=rememberCoroutineScope()
    val latestBrowse by rememberUpdatedState(data.browseGroupId)
    LaunchedEffect(data.browseGroupId,homeGroupIds) {
        if(!pager.isScrollInProgress && homeGroupIds.getOrNull(pager.settledPage)!=data.browseGroupId)
            pager.scrollToPage(homeGroupIds.indexOf(data.browseGroupId).coerceAtLeast(0))
    }
    LaunchedEffect(pager,homeGroupIds) {
        snapshotFlow{pager.settledPage}.drop(1).collect { index ->
            homeGroupIds.getOrNull(index)?.takeIf{it!=latestBrowse}?.let{vm.setting("browseGroupId",it.toString())}
        }
    }
    val sortSettings=remember(data.settings){data.settings.filterKeys{it.startsWith("sort_ping_") || it.startsWith("sort_group_") || it.startsWith("sort_mode_group_") || it.startsWith("legacy.preference.anybox_nodes.sort_group_")}}
    val autoAllowed=remember(structuralRev,enabledIds){activeNodes.any{!it.outbound.contains("\"custom\"") || runCatching{JSONObject(it.outbound).optString("type")!="custom"}.getOrDefault(false)}}
    val showAddress=data.bool("alwaysShowAddress")
    // Pre-normalized lowercase search index keyed strictly on structuralRevision (never rebuilt on ping/status ticks).
    val searchNamesById=remember(structuralRev) {
        HashMap<Long,String>(data.nodes.size*4/3+1).apply {
            for(n in data.nodes) put(n.id,n.name.lowercase(java.util.Locale.ROOT))
        }
    }
    // Pre-parsed protocol & optional host:port metadata keyed strictly on (structuralRevision, showAddress).
    val nodeMetaCache=remember(structuralRev,showAddress) {
        HashMap<Long,Pair<String,String>>(data.nodes.size*4/3+1)
    }
    val staticSortSettings=remember(sortSettings) {
        sortSettings.filterKeys { !it.startsWith("sort_ping_") }
    }
    // Cached structural bucketing + static (DEFAULT/NAME) indices; ping updates only re-sort groups in LATENCY mode.
    val staticGroupIndex=remember(structuralRev,orderedGroups,staticSortSettings) {
        val buckets=HashMap<Long,ArrayList<Int>>(orderedGroups.size*2+1)
        data.nodes.forEachIndexed { idx,n ->
            buckets.getOrPut(n.groupId) { ArrayList() }.add(idx)
        }
        val orderByGroup=HashMap<Long,List<Int>>(orderedGroups.size*2+1)
        val latencyGroups=HashSet<Long>()
        for(g in orderedGroups) {
            val indices=buckets[g.id]
            if(indices==null || indices.isEmpty()) {
                orderByGroup[g.id]=emptyList()
            } else {
                val mode=nodeSortMode(data,g)
                if(mode==NodeSortMode.LATENCY) {
                    latencyGroups.add(g.id)
                    orderByGroup[g.id]=indices
                } else {
                    val cmp=nodeComparator(mode)
                    indices.sortWith { a,b -> cmp.compare(data.nodes[a],data.nodes[b]) }
                    orderByGroup[g.id]=indices
                }
            }
        }
        Pair(orderByGroup,latencyGroups)
    }
    val baseGroupNodes=remember(data.nodes,staticGroupIndex,sortSettings) {
        val (orderByGroup,latencyGroups)=staticGroupIndex
        val allNodes=data.nodes
        val grouped=HashMap<Long,List<Node>>(orderedGroups.size*2+2)
        var totalEnabled=0
        for(g in orderedGroups) {
            val indices=orderByGroup[g.id]
            if(indices==null || indices.isEmpty()) {
                grouped[g.id]=emptyList()
            } else {
                val list=ArrayList<Node>(indices.size)
                for(idx in indices) {
                    if(idx in allNodes.indices) list.add(allNodes[idx])
                }
                if(g.id in latencyGroups) {
                    list.sortWith(nodeComparator(data,g))
                }
                grouped[g.id]=list
                if(g.enabled) totalEnabled+=list.size
            }
        }
        val allEnabled=ArrayList<Node>(totalEnabled)
        for(g in orderedGroups) {
            if(g.enabled) grouped[g.id]?.let { allEnabled.addAll(it) }
        }
        grouped[0L]=allEnabled
        grouped
    }
    val trimmedSearch=search.trim()
    val loweredSearch=remember(trimmedSearch){trimmedSearch.lowercase(java.util.Locale.ROOT)}
    val searchState by produceState<Triple<Map<Long,List<Node>>,String,Map<Long,List<Node>>>>(
        initialValue=Triple(baseGroupNodes,"",baseGroupNodes),
        baseGroupNodes,
        orderedGroups,
        loweredSearch,
        searchNamesById,
    ) {
        if(loweredSearch.isBlank()) {
            value=Triple(baseGroupNodes,"",baseGroupNodes)
        } else if(data.nodes.size<=300) {
            val out=HashMap<Long,List<Node>>(orderedGroups.size*2+2)
            val allMatched=ArrayList<Node>()
            for(g in orderedGroups) {
                val list=baseGroupNodes[g.id].orEmpty()
                val matched=list.filter { (searchNamesById[it.id] ?: it.name.lowercase(java.util.Locale.ROOT)).contains(loweredSearch) }
                out[g.id]=matched
                if(g.enabled) allMatched.addAll(matched)
            }
            out[0L]=allMatched
            value=Triple(baseGroupNodes,loweredSearch,out)
        } else {
            val filtered=kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
                val out=HashMap<Long,List<Node>>(orderedGroups.size*2+2)
                val allMatched=ArrayList<Node>()
                var scanned=0
                for(g in orderedGroups) {
                    val list=baseGroupNodes[g.id].orEmpty()
                    val matched=ArrayList<Node>()
                    for(n in list) {
                        if((++scanned and 127)==0) ensureActive()
                        val key=searchNamesById[n.id] ?: n.name.lowercase(java.util.Locale.ROOT)
                        if(key.contains(loweredSearch)) matched.add(n)
                    }
                    out[g.id]=matched
                    if(g.enabled) allMatched.addAll(matched)
                }
                out[0L]=allMatched
                out
            }
            value=Triple(baseGroupNodes,loweredSearch,filtered)
        }
    }
    val searchPending=loweredSearch.isNotBlank() && (searchState.first!=baseGroupNodes || searchState.second!=loweredSearch)
    val groupNodes=if(loweredSearch.isBlank()) baseGroupNodes else searchState.third
    LaunchedEffect(data.browseGroupId,search) { selectingNodes=false;selectedNodes=emptySet() }
    LaunchedEffect(data.nodes) {
        if(selectedNodes.isEmpty()) return@LaunchedEffect
        val validIds=HashSet<Long>(data.nodes.size*4/3+1)
        for(n in data.nodes) validIds.add(n.id)
        selectedNodes=selectedNodes.intersect(validIds)
    }
    fun deleteNodes(ids:Set<Long>) {
        if(ids.isEmpty() || searchPending)return
        val chains=com.zane.zanebox.subscription.nodeRemovalIds(data.nodes,ids).size-ids.size
        val action={vm.deleteNodes(ids);selectedNodes=emptySet();selectingNodes=false}
        if(ids.size==1 && chains==0 && !data.bool("confirmProfileDelete"))action()
        else confirm=(t("删除 %s 个节点？",ids.size)+if(chains>0)t("同时删除依赖它们的 %s 个代理链。",chains) else "") to action
    }
    BackHandler(selectingNodes) { selectingNodes=false;selectedNodes=emptySet() }
    BackHandler(page!=0 && subpage.isBlank()) {page=0}
    ZaneTheme(data) {
        val linearUi=skinPalette.name!="prism"
        CompositionLocalProvider(LocalUiSnackbar provides snackbar,LocalUiBusy provides busy,LocalUiReload provides (if(dirty && runtime.state==2)({vm.service.reload()})else null)) {
        Box(Modifier.fillMaxSize().semantics{testTagsAsResourceId=true}) {
            UiBackdrop(Modifier.fillMaxSize(),home=page==0)
            NativeHomeAppearance(page==0 && !linearUi) {
            val floatingHomeBar=page==0 && !linearUi && data.bool("showBottomBar")
            var homeBarHeight by remember {mutableStateOf(0.dp)}
            val density=androidx.compose.ui.platform.LocalDensity.current
            val homeBarOverlap=(homeBarHeight-WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()).coerceAtLeast(0.dp)
            Scaffold(containerColor=androidx.compose.ui.graphics.Color.Transparent,contentColor=MaterialTheme.colorScheme.onSurface,
                topBar={if(page!=0)TopAppBar(expandedHeight=56.dp,title={Text(uiText(if(page==1)"智能分流" else "设置"),fontFamily=MaterialTheme.typography.titleLarge.fontFamily,fontSize=20.sp,fontWeight=FontWeight.SemiBold)},
                    navigationIcon={IconButton(onClick={page=0},modifier=Modifier.testTag("main_back")){Icon(Icons.AutoMirrored.Outlined.ArrowBack,"返回")}},
                    actions={if(page==1) {
                        CompactActionButton(Icons.Outlined.Download,uiText("立即更新规则"),"smart_update",{vm.updateAllSmartRules()})
                        Spacer(Modifier.width(if(linearUi)2.dp else 6.dp))
                        SmartMenu(data,vm){subpage=it}
                        Spacer(Modifier.width(6.dp))
                    }},colors=TopAppBarDefaults.topAppBarColors(containerColor=androidx.compose.ui.graphics.Color.Transparent))},
                snackbarHost={if(subpage.isBlank() && !nodeEdit && !groupEdit && !ruleEdit && !mergeEdit && editor==null && info==null && subscriptionOptions==null && speedNode==null)SnackbarHost(snackbar,Modifier.padding(bottom=if(floatingHomeBar)homeBarOverlap else 0.dp))},
                bottomBar={Column {
                    if(!floatingHomeBar && dirty && runtime.state==2)ApplyChangesRow({vm.service.reload()},if(linearUi && data.bool("showBottomBar"))Modifier else Modifier.navigationBarsPadding())
                    if(linearUi && data.bool("showBottomBar"))WhiteNavigation(page){page=it}
                }}) {padding->
                @Composable fun HomeHeader(homeGroupId:Long) {
                    val chipState=rememberLazyListState()
                    LaunchedEffect(homeGroupId,homeGroupIds) {
                        if(data.groups.isNotEmpty())chipState.animateScrollToItem(homeGroupIds.indexOf(homeGroupId).coerceAtLeast(0))
                    }
                    Column(Modifier.fillMaxWidth().padding(horizontal=16.dp,vertical=2.dp)) {
                        val colon=if(language=="en")": " else "："
                        Row(Modifier.fillMaxWidth().testTag("home_header").padding(top=2.dp,bottom=10.dp),verticalAlignment=Alignment.CenterVertically) {
                            if(linearUi) {
                                Row(Modifier.weight(1f),verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(10.dp)) {
                                    Surface(shape=MaterialTheme.shapes.small,color=skinSurfaceElevated,border=androidx.compose.foundation.BorderStroke(1.dp,skinDivider)) {
                                        Icon(painterResource(R.drawable.ic_locus_notification),null,Modifier.padding(5.dp).size(18.dp),tint=skinPrimaryDark)
                                    }
                                    Text("Locus",fontSize=20.sp,fontFamily=MaterialTheme.typography.titleLarge.fontFamily,fontWeight=FontWeight.SemiBold,letterSpacing=(-0.3).sp)
                                }
                            }
                            else Text(uiText("已选")+colon+(if(data.bool("homeAutoSelect"))uiText("自动选择") else data.nodes.firstOrNull{it.id==data.selectedNodeId}?.name ?: uiText("未选择节点")),
                                fontSize=13.sp,color=MaterialTheme.colorScheme.onSurfaceVariant,maxLines=1,overflow=TextOverflow.Ellipsis,modifier=Modifier.weight(1f).testTag("home_selected_node"))
                            if(searching) CompactActionButton(Icons.Outlined.Close,"收起搜索","search_toggle",{search="";searching=false})
                            else CompactActionButton(painterResource(R.drawable.zb_ref_abc_ic_search_api_material),"搜索节点","search_toggle",{searching=true})
                            Spacer(Modifier.width(if(linearUi)2.dp else 6.dp))
                            Box {var add by remember{mutableStateOf(false)}
                                CompactActionButton(painterResource(R.drawable.zb_ref_ic_action_note_add),"添加节点","add_nodes",{add=true})
                                DropdownMenu(add,{add=false}){addActions.forEach{(title,action)->DropdownMenuItem(text={Text(uiText(title))},onClick={add=false;action()})}}
                            }
                            Spacer(Modifier.width(if(linearUi)2.dp else 6.dp));UiMenu(moreActions,"node_menu",circle=true)
                        }
                        if(linearUi) {
                            val selectedNode=data.nodes.firstOrNull{it.id==if(data.bool("homeAutoSelect"))autoNodeId else data.selectedNodeId}
                            val selectedProto=remember(selectedNode?.outbound){selectedNode?.let{runCatching{JSONObject(it.outbound).optString("type").uppercase()}.getOrDefault("")}.orEmpty()}
                            WhiteConnectionCard(
                                selected=if(data.bool("homeAutoSelect"))uiText("自动选择")+selectedNode?.let{" · "+it.name}.orEmpty() else selectedNode?.name ?: uiText("未选择节点"),
                                subtitle=selectedProto,
                                state=runtime.state,
                                serviceMode=data.setting("serviceMode"),
                                routeMode=data.setting("routeMode"),
                                onToggle=::toggle,
                                proxyCore=com.zane.zanebox.core.CoreFeatureFlags.effectiveProxyCore(data.setting("proxyCore")),
                                onSelectCore=if(com.zane.zanebox.core.CoreFeatureFlags.MULTI_CORE_UI_ENABLED) { core ->
                                    if (vm.isExtraCoreInstalled(core)) vm.setting("proxyCore", core)
                                    else downloadCoreKind = core
                                } else null,
                                coreStatuses=coreStatuses,
                                onSelectRouteMode={ mode -> vm.setting("routeMode", mode) },
                                blockWebRtc=data.bool("blockWebRtc"),
                                onToggleWebRtc={ enabled -> vm.setting("blockWebRtc", enabled.toString()) },
                            )
                            Spacer(Modifier.height(10.dp))
                        } else {
                            HomeQuickControlsRow(
                                routeMode=data.setting("routeMode"),
                                onSelectRouteMode={ mode -> vm.setting("routeMode", mode) },
                                blockWebRtc=data.bool("blockWebRtc"),
                                onToggleWebRtc={ enabled -> vm.setting("blockWebRtc", enabled.toString()) },
                                enabled=runtime.state!=1 && runtime.state!=3,
                                modifier=Modifier.padding(bottom=4.dp),
                            )
                        }
                        AnimatedVisibility(
                            visible=searching,
                            enter=expandVertically(ZaneMotion.fastSpatial()) + fadeIn(ZaneMotion.fastEffects()),
                            exit=shrinkVertically(ZaneMotion.fastSpatial()) + fadeOut(ZaneMotion.fastEffects()),
                        ) {
                            val searchFocus=remember { FocusRequester() }
                            LaunchedEffect(Unit) { runCatching { searchFocus.requestFocus() } }
                            Column {
                                OutlinedTextField(
                                    search,
                                    {search=it},
                                    label={Text(uiText("搜索节点"))},
                                    singleLine=true,
                                    modifier=Modifier.fillMaxWidth().focusRequester(searchFocus).testTag("node_search"),
                                    trailingIcon={IconButton(onClick={search="";searching=false}){Icon(Icons.Outlined.Close,"关闭搜索")}},
                                )
                                Spacer(Modifier.height(10.dp))
                            }
                        }
                        if(com.zane.zanebox.core.CoreFeatureFlags.CORE_UPDATE_ENABLED && coreUpdateReminder.showHomeBanner) {
                            HomeCoreUpdateBanner(
                                reminder=coreUpdateReminder,
                                onView={ subpage="general-cores" },
                                onDismiss={ vm.dismissHomeCoreUpdateBanner() },
                            )
                            Spacer(Modifier.height(8.dp))
                        }
                        if(data.groups.isNotEmpty()) {
                            LazyRow(modifier=Modifier.testTag("home_groups"),state=chipState,horizontalArrangement=Arrangement.spacedBy(8.dp)) {
                                item{HomeGroupChip(uiText("全部"),homeGroupId==0L,{pageScope.launch{pager.animateScrollToPage(0)}},modifier=Modifier.testTag("group_all"))}
                                items(orderedGroups,key={it.id}){g->HomeGroupChip(g.name,homeGroupId==g.id,{pageScope.launch{pager.animateScrollToPage(homeGroupIds.indexOf(g.id))}},onLongClick={menuGroupId=g.id},active=g.enabled,modifier=Modifier.testTag("group_${g.id}"))}
                            }
                            Spacer(Modifier.height(8.dp))
                        }
                        HomeTestProgressBanner(vm)
                    }
                }
                @Composable fun PageContent(homeGroupId:Long) {
                val listState=rememberLazyListState()
                val visibleNodes=groupNodes[homeGroupId].orEmpty()
                val dragKey=if(homeGroupId in staticGroupIndex.second) visibleNodes else Triple(structuralRev,loweredSearch,homeGroupId)
                val visibleIds=remember(dragKey){visibleNodes.map{it.id}}
                val groupIdByNodeId=remember(dragKey){HashMap<Long,Long>(visibleNodes.size*4/3+1).apply { for(n in visibleNodes) put(n.id,n.groupId) }}
                val drag=rememberDragSort(visibleIds,listState,canMove={from,to->groupIdByNodeId[from]==groupIdByNodeId[to]}){vm.reorderNodes(it.filterIsInstance<Long>())}
                val nodes=remember(drag.dragging,drag.order,visibleNodes){
                    if(drag.dragging==null) visibleNodes else {
                        val byId=HashMap<Long,Node>(visibleNodes.size*4/3+1).apply { for(n in visibleNodes) put(n.id,n) }
                        drag.order.mapNotNull{byId[it]}
                    }
                }
                val latencyMeasurer=androidx.compose.ui.text.rememberTextMeasurer()
                val latencyDensity=androidx.compose.ui.platform.LocalDensity.current
                val latencyMono=skinPalette.monoNumbers
                val latencyMinWidth=remember(latencyMono,latencyDensity) {
                    val sampleStyle=androidx.compose.ui.text.TextStyle(
                        fontFamily=androidx.compose.ui.text.font.FontFamily.Monospace,
                        fontSize=12.sp,
                        fontFeatureSettings="tnum",
                    )
                    with(latencyDensity){latencyMeasurer.measure("9999 ms",sampleStyle).size.width.toDp()}
                }
                LazyColumn(Modifier.fillMaxSize().padding(if(page==0)PaddingValues(0.dp)else padding).consumeWindowInsets(if(page==0)PaddingValues(0.dp)else padding).testTag(if(page!=0 || homeGroupId==pagerGroups.value.getOrNull(pager.currentPage))"page_list" else "home_page_$homeGroupId"),state=listState,
                    contentPadding=PaddingValues(start=16.dp,end=16.dp,top=if(page==0)2.dp else 0.dp,bottom=(if(floatingHomeBar)homeBarHeight else 0.dp)+(if(page==0)8.dp else 16.dp)),verticalArrangement=Arrangement.spacedBy(8.dp)) {
                    when(page) {
                        0->{
                            if(homeGroupId==0L && search.isBlank())item {
                                val intervalLabel=when(val iv=data.setting("urlTestInterval")){"1m"->t("1 分钟");"5m"->t("5 分钟");"10m"->t("10 分钟");"30m"->t("30 分钟");"1h"->t("1 小时");else->iv}
                                val autoSelected=data.bool("homeAutoSelect")
                                UiCard(selected=linearUi && autoSelected) {
                                    Row(
                                        Modifier.fillMaxWidth().heightIn(min=60.dp)
                                            .then(if(autoAllowed)Modifier.clickable{vm.service.selectAuto()} else Modifier)
                                            .testTag("home_auto").padding(start=8.dp,end=16.dp,top=10.dp,bottom=10.dp),
                                        verticalAlignment=Alignment.CenterVertically,
                                    ) {
                                        RadioButton(autoSelected,onClick={vm.service.selectAuto()},enabled=autoAllowed)
                                        Column(Modifier.weight(1f),verticalArrangement=Arrangement.spacedBy(2.dp)) {
                                            Text(uiText("自动选择"),fontSize=14.sp,fontWeight=if(autoSelected)FontWeight.SemiBold else FontWeight.Medium)
                                            Text(data.nodes.firstOrNull{it.id==autoNodeId}?.let { t("当前：%s · 每 %s 测速",it.name,intervalLabel) } ?: t("选择延迟最低的可用节点 · 每 %s 测速",intervalLabel),
                                                fontSize=12.sp,lineHeight=16.sp,color=MaterialTheme.colorScheme.onSurfaceVariant,maxLines=1,overflow=TextOverflow.Ellipsis)
                                        }
                                        Icon(Icons.Outlined.AutoMode,null,Modifier.size(18.dp),tint=if(autoSelected)skinPrimary else skinSecondaryText)
                                    }
                                }
                            }
                            if(selectingNodes && !searchPending && nodes.isNotEmpty())item {
                                NodeSelectionBar(selectingNodes,selectedNodes.size,"home",{selectingNodes=!selectingNodes;selectedNodes=emptySet()},{if(!searchPending)selectedNodes=nodes.map{it.id}.toSet()},{deleteNodes(selectedNodes)})
                            }
                            items(nodes,key={it.id},contentType={"node"}){n->
                                val enabled=n.groupId in enabledIds
                                val isNodeSelected=!data.bool("homeAutoSelect") && data.selectedNodeId==n.id
                                val parsedNodeMeta=remember(n.id,structuralRev,showAddress) {
                                    nodeMetaCache.getOrPut(n.id) { extractNodeMetaFast(n.outbound,showAddress) }
                                }
                                val itemModifier=(if(drag.dragging!=null) Modifier.animateItem(placementSpec=if(drag.dragging==n.id)null else ZaneMotion.defaultSpatial()) else Modifier)
                                    .then(if(selectingNodes || searchPending)Modifier else drag.modifier(n.id))
                                UiCard(itemModifier,selected=linearUi && isNodeSelected) {
                                    Row(Modifier.fillMaxWidth().heightIn(min=60.dp).padding(start=8.dp,end=4.dp),verticalAlignment=Alignment.CenterVertically) {
                                    if(selectingNodes)Checkbox(n.id in selectedNodes,{checked->if(!searchPending)selectedNodes=if(checked)selectedNodes+n.id else selectedNodes-n.id},enabled=!searchPending,modifier=Modifier.testTag("home_node_check_${n.id}"))
                                    else RadioButton(isNodeSelected,onClick={if(enabled && !searchPending)vm.service.selectNode(n.id)},enabled=enabled && !searchPending)
                                    Column(
                                        Modifier.weight(1f)
                                            .clickable(enabled=(selectingNodes || enabled) && !searchPending,onClick={if(selectingNodes)selectedNodes=if(n.id in selectedNodes)selectedNodes-n.id else selectedNodes+n.id else vm.service.selectNode(n.id)})
                                            .testTag("node_${n.id}")
                                            .padding(vertical=10.dp),
                                        verticalArrangement=Arrangement.spacedBy(3.dp),
                                    ) {
                                        Text(n.name,fontSize=14.sp,fontWeight=if(isNodeSelected)FontWeight.SemiBold else FontWeight.Medium,maxLines=2,overflow=TextOverflow.Ellipsis)
                                        if(parsedNodeMeta.first.isNotBlank() || parsedNodeMeta.second.isNotBlank()) {
                                            Row(verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(6.dp)) {
                                                if(parsedNodeMeta.first.isNotBlank()) {
                                                    if(linearUi) Surface(color=skinSurfaceElevated,shape=MaterialTheme.shapes.extraSmall) {
                                                        Text(parsedNodeMeta.first,Modifier.padding(horizontal=5.dp,vertical=1.dp),fontSize=11.sp,fontFamily=androidx.compose.ui.text.font.FontFamily.Monospace,color=skinSecondaryText,maxLines=1)
                                                    } else Text(parsedNodeMeta.first,fontSize=11.sp,color=MaterialTheme.colorScheme.onSurfaceVariant,maxLines=1)
                                                }
                                                if(parsedNodeMeta.second.isNotBlank()) {
                                                    Text(parsedNodeMeta.second,fontSize=12.sp,fontFamily=if(skinPalette.monoNumbers)androidx.compose.ui.text.font.FontFamily.Monospace else androidx.compose.ui.text.font.FontFamily.Default,color=skinPalette.textTertiary,maxLines=1,overflow=TextOverflow.Ellipsis)
                                                }
                                            }
                                        }
                                    }
                                    HomeNodeLatencyCell(node=n,vm=vm,enabled=enabled && !searchPending,minColWidth=latencyMinWidth)
                                    IconButton(onClick={if(!searchPending)info=n},enabled=!searchPending,modifier=Modifier.testTag("node_info_${n.id}")){Icon(painterResource(R.drawable.zb_ref_ic_baseline_info_24),"节点详情",Modifier.size(20.dp),tint=skinSecondaryText)}
                                    if(!searchPending) UiMenu({listOf("链式代理" to {chainNode=n;editorSaveError=""},"编辑" to {nodeForm(n)},"测试延迟" to {vm.service.testNodes(listOf(n.id))},"速度测试" to {speedNode=n.id},"分享" to {share(shareText(listOf(n)))},"二维码" to {qr=shareText(listOf(n))},"复制" to {copy(shareText(listOf(n)))},"节点区域" to {form("节点区域",listOf("hk/us/kr/jp/sg/tw（留空自动）" to data.setting("nodeRegion.${n.id}"))){val key="nodeRegion.${n.id}";val region=it[0].trim().lowercase(java.util.Locale.ROOT);validatePreference(key,region);vm.setting(key,region)}},"多选" to {if(!searchPending){selectingNodes=true;selectedNodes=selectedNodes+n.id}},"删除" to {deleteNodes(setOf(n.id))}).filter{enabled || it.first !in listOf("测试延迟","速度测试")}},"node_menu_${n.id}")
                                } }
                            }
                            if(nodes.isEmpty())item {
                                Column(Modifier.fillMaxWidth().padding(vertical=56.dp),horizontalAlignment=Alignment.CenterHorizontally,verticalArrangement=Arrangement.spacedBy(12.dp)) {
                                    Surface(shape=MaterialTheme.shapes.medium,color=skinSurfaceElevated,border=androidx.compose.foundation.BorderStroke(1.dp,skinDivider)) {
                                        Icon(if(data.nodes.isEmpty())Icons.Outlined.Dns else Icons.Outlined.SearchOff,null,Modifier.padding(14.dp).size(24.dp),tint=skinSecondaryText)
                                    }
                                    Text(uiText(if(data.nodes.isEmpty())"暂无节点，点右上角添加节点或订阅" else "未找到匹配节点"),fontSize=14.sp,color=MaterialTheme.colorScheme.onSurfaceVariant)
                                    if(data.nodes.isEmpty()) {
                                        OutlinedButton(onClick={groupForm()}) {
                                            Icon(Icons.Outlined.Add,null,Modifier.size(16.dp))
                                            Spacer(Modifier.width(6.dp))
                                            Text(uiText("添加订阅"),fontSize=12.sp)
                                        }
                                    }
                                }
                            }
                            if(runtime.error.isNotBlank())item{UiNotice(kind=NoticeKind.ERROR,text=runtime.error)}
                        }
                        2->{item{SettingsHub(onOpen={subpage=it},clashApi=data.bool("clashApi"),coreReminder=if(com.zane.zanebox.core.CoreFeatureFlags.CORE_UPDATE_ENABLED) coreUpdateReminder else com.zane.zanebox.core.CoreUpdateReminderState())}}
                    }
                }
                }
                if(page==0)Column(Modifier.fillMaxSize().padding(padding).consumeWindowInsets(padding)) {
                    HomeHeader(pagerGroups.value.getOrNull(pager.currentPage) ?: data.browseGroupId)
                    HorizontalPager(pager,beyondViewportPageCount=1,key={pagerGroups.value.getOrNull(it) ?: -(it+1L)},userScrollEnabled=!selectingNodes,modifier=Modifier.weight(1f).fillMaxWidth().testTag("home_pager")){index->Box(Modifier.fillMaxSize().then(if(index==pager.currentPage)Modifier else Modifier.clearAndSetSemantics{})){pagerGroups.value.getOrNull(index)?.let{PageContent(it)}}}
                } else if(page==1)SmartPanel(data,vm,{title,fields,save->form(title,fields,save)},onRules={subpage="rules"},onMerges={subpage="merges"},onOpen={subpage=it},modifier=Modifier.fillMaxSize().padding(padding).consumeWindowInsets(padding))
                else PageContent(data.browseGroupId)
            }
            if(floatingHomeBar)Column(Modifier.align(Alignment.BottomCenter).onSizeChanged{homeBarHeight=with(density){it.height.toDp()}}) {
                if(dirty && runtime.state==2)ApplyChangesRow({vm.service.reload()})
                HomeToolbar(runtime.state,{page=it},::toggle)
            }
            }
            if(busy)LinearProgressIndicator(Modifier.fillMaxWidth().align(Alignment.TopCenter).testTag("busy"))
            if(subpage.isNotBlank())CompositionLocalProvider(LocalUiListState provides subpageLists.getOrPut(subpage){androidx.compose.foundation.lazy.LazyListState()}) {SettingsDestination(subpage.substringAfterLast('>'),data,vm,{subpage=subpage.substringBeforeLast('>',"")},{subpage="$subpage>$it"},::form,
                backup={scope->backupScope=scope;backupFile.launch("locus-backup.zip")},restore={restoreFile.launch(arrayOf("application/zip","application/octet-stream"))},
                groupEdit=::groupForm,ruleEdit=::ruleForm,mergeEdit=::mergeForm,subscriptionEdit={subscriptionOptions=it},share=::share,copy=::copy,qr=::showQr,exportNodes=::exportNodes,toggle=::toggle)}
            if(selector)ChoiceDialog("跳转分组",data.browseGroupId.toString(),listOf("0" to uiText("全部分组"))+data.groups.map{it.id.toString() to it.name},{selector=false},translateChoices=false){vm.setting("browseGroupId",it)}
            data.groups.firstOrNull{it.id==menuGroupId}?.let {group->
                val actions=listOf((if(group.enabled)"停用分组" else "启用分组") to {vm.edit{d->d.copy(groups=d.groups.map{if(it.id==group.id)it.copy(enabled=!it.enabled)else it})}})+
                    (if(group.subscriptionUrl.isNotBlank())listOf("更新订阅" to {vm.updateGroup(group)})else emptyList())+
                    listOf("编辑" to {groupForm(group)},"订阅选项" to {subscriptionOptions=group})+proxyActions(group)+
                    listOf("分享分组" to {share(shareText(data.nodes.filter{it.groupId==group.id}))},"删除" to {if(data.bool("confirmProfileDelete"))confirm="删除分组及其全部节点、依赖代理链？" to {vm.deleteGroup(group.id)}else vm.deleteGroup(group.id)})
                UiAlertDialog(onDismissRequest={menuGroupId=null},title={Text(group.name)},text={LazyColumn(Modifier.heightIn(max=440.dp).testTag("home_group_menu")) {
                    items(actions,key={it.first}){(label,action)->TextButton(onClick={menuGroupId=null;action()},modifier=Modifier.fillMaxWidth()){Text(uiText(label))}}
                }},confirmButton={TextButton(onClick={menuGroupId=null}){Text(uiText("取消"))}})
            }
    if(chainsOpen)ChainSettingsPage(data,{chainsOpen=false},{chainGroup=it;editorSaveError=""},{chainNode=it;editorSaveError=""}, {nodeForm(protocol="chain")})
    if(chainNode!=null || chainGroup!=null)ChainRouteEditor(chainNode,chainGroup,data,{if(!editorSaving){chainNode=null;chainGroup=null}},editorSaving,editorSaveError) {name,targets->
        if(!editorSaving) {
            editorSaving=true
            val saved={editorSaving=false;chainNode=null;chainGroup=null}
            val failed:(String)->Unit={editorSaving=false;editorSaveError=it}
            chainNode?.let{if(isChainNode(it))vm.saveNode(it.copy(name=name).withChainTargets(targets),onSaved=saved,onError=failed)else vm.createChainNode(it,name,targets,onSaved=saved,onError=failed)}
                ?: chainGroup?.let{if(isChainGroup(it))vm.saveGroup(it.copy(name=name).withChainTargets(targets),false,onSaved=saved,onError=failed)else vm.createChainGroup(it,name,targets,onSaved=saved,onError=failed)}
        }
    }

    if(nodeEdit)NodeEditor(editNode,data,initialProtocol=initialProtocol,{nodeEdit=false},saveError=editorSaveError,saving=editorSaving,onCreateChain={chainNode=editNode;nodeEdit=false;editorSaveError=""}){value->if(editorSaving)return@NodeEditor;editorSaving=true;
                vm.saveNode(value,onSaved={editorSaving=false;nodeEdit=false},onError={editorSaving=false;editorSaveError=it})
            }
            if(groupEdit)GroupEditor(editGroup,data,{groupEdit=false},saveError=editorSaveError,saving=editorSaving,onCreateChain={chainGroup=editGroup;groupEdit=false;editorSaveError=""}){value->if(editorSaving)return@GroupEditor;editorSaving=true;val g=value.copy(id=editGroup?.id ?: 0,order=editGroup?.order ?: data.groups.size);vm.saveGroup(g,g.subscriptionUrl.isNotBlank() && (editGroup==null || editGroup?.subscriptionUrl!=g.subscriptionUrl),onSaved={editorSaving=false;groupEdit=false},onError={editorSaving=false;editorSaveError=it})}
            if(ruleEdit)RuleEditor(editRule,data,{ruleEdit=false},saveError=editorSaveError,saving=editorSaving){value->if(editorSaving)return@RuleEditor;editorSaving=true;vm.edit(onSaved={editorSaving=false;ruleEdit=false},onError={editorSaving=false;editorSaveError=it}){d->val r=value.copy(id=editRule?.id ?: vm.store.nextId(),order=editRule?.order ?: d.rules.size);d.copy(rules=d.rules.filter{it.id!=r.id}+r)}}
            if(mergeEdit)MergeEditor(editMerge,data,{mergeEdit=false},saveError=editorSaveError,saving=editorSaving){value->if(editorSaving)return@MergeEditor;editorSaving=true;vm.edit(onSaved={editorSaving=false;mergeEdit=false},onError={editorSaving=false;editorSaveError=it}){d->val m=value.copy(id=editMerge?.id ?: vm.store.nextId());d.copy(merges=d.merges.filter{it.id!=m.id}+m)}}
            editor?.let{TextEditPage(it,{editor=null})}
            info?.let{NodeInfo(it,data,vm){info=null}}
            subscriptionOptions?.let{SubscriptionOptionsDialog(it,vm){subscriptionOptions=null}}
            qr?.let{QrDialog(it,vm){qr=null}}
            speedNode?.let{SpeedDialog(vm,it){speedNode=null}}
            confirm?.let{(text,action)->UiAlertDialog(onDismissRequest={confirm=null},title={Text(uiText("确认操作"))},text={Text(uiText(text))},confirmButton={TextButton(onClick={action();confirm=null}){Text(uiText("确认"))}},dismissButton={TextButton(onClick={confirm=null}){Text(uiText("取消"))}})}
            downloadCoreKind?.let { kind ->
                ExtraCoreDownloadDialog(
                    kind=kind,
                    status=coreStatuses[kind],
                    proxyPort=vm.extraCoreProxyPort(),
                    onStart={ vm.downloadExtraCore(kind, autoSelect = true, onSuccess = { downloadCoreKind = null }) },
                    onCancel={ vm.cancelExtraCoreDownload(kind) },
                    onDismiss={ downloadCoreKind = null },
                )
            }
            pending?.let{ImportDialog(it,data,busy || importing,{name,groupId->vm.confirmImport(name,groupId)},vm::cancelImport)}
        }
        }
    }
}

@Composable private fun HomeTestProgressBanner(vm:AppViewModel) {
    val testProgress by vm.service.testProgress.collectAsStateWithLifecycle()
    if(testProgress.running) {
        Text(
            uiTestProgress(testProgress.completed,testProgress.total),
            fontSize=12.sp,
            color=MaterialTheme.colorScheme.onSurfaceVariant,
            modifier=Modifier.testTag("latency_progress"),
        )
        Spacer(Modifier.height(6.dp))
    }
}

private fun extractJsonStringFieldFast(json:String,key:String):String? {
    val needle="\"$key\""
    var pos=json.indexOf(needle)
    while(pos>=0) {
        var i=pos+needle.length
        while(i<json.length && json[i].isWhitespace()) i++
        if(i<json.length && json[i]==':') {
            i++
            while(i<json.length && json[i].isWhitespace()) i++
            if(i<json.length && json[i]=='"') {
                val start=i+1
                var end=start
                while(end<json.length) {
                    val c=json[end]
                    if(c=='\\') return null // fallback to JSONObject for escaped strings
                    if(c=='"') return json.substring(start,end)
                    end++
                }
            }
            return null
        }
        pos=json.indexOf(needle,pos+needle.length)
    }
    return null
}

private fun extractJsonIntFieldFast(json:String,key:String):Int? {
    val needle="\"$key\""
    var pos=json.indexOf(needle)
    while(pos>=0) {
        var i=pos+needle.length
        while(i<json.length && json[i].isWhitespace()) i++
        if(i<json.length && json[i]==':') {
            i++
            while(i<json.length && json[i].isWhitespace()) i++
            val start=i
            if(i<json.length && json[i]=='-') i++
            while(i<json.length && json[i].isDigit()) i++
            if(i>start) return json.substring(start,i).toIntOrNull()
            return null
        }
        pos=json.indexOf(needle,pos+needle.length)
    }
    return null
}

internal fun extractNodeMetaFast(outbound:String,showAddress:Boolean):Pair<String,String> {
    val fastType=extractJsonStringFieldFast(outbound,"type")
    if(fastType!=null) {
        if(!showAddress) return fastType.uppercase(java.util.Locale.ROOT) to ""
        val server=extractJsonStringFieldFast(outbound,"server")
        val port=extractJsonIntFieldFast(outbound,"server_port")
        if(server!=null && port!=null) {
            val host=if(server.contains(':') && !server.startsWith('[')) "[$server]" else server
            return fastType.uppercase(java.util.Locale.ROOT) to "$host:$port"
        }
    }
    return runCatching {
        val node=JSONObject(outbound)
        val type=node.optString("type").uppercase(java.util.Locale.ROOT)
        if(!showAddress) return type to ""
        var server=node.optString("server")
        var port=node.optInt("server_port")
        if(server.isBlank() && type=="WIREGUARD") {
            node.optJSONArray("peers")?.optJSONObject(0)?.let { peer ->
                server=peer.optString("address")
                if(port<=0) port=peer.optInt("port")
            }
        }
        val host=if(server.contains(':') && !server.startsWith('[')) "[$server]" else server
        type to (if(host.isNotBlank() && port>0)"$host:$port" else server)
    }.getOrDefault("" to "")
}

@Composable private fun HomeNodeLatencyCell(node:Node,vm:AppViewModel,enabled:Boolean,minColWidth:androidx.compose.ui.unit.Dp) {
    val testingNodes by vm.service.testingNodes.collectAsStateWithLifecycle()
    val isTesting=node.id in testingNodes
    HomeNodeLatencyText(node=node,isTesting=isTesting,vm=vm,enabled=enabled,minColWidth=minColWidth)
}

@Composable private fun HomeNodeLatencyText(node:Node,isTesting:Boolean,vm:AppViewModel,enabled:Boolean,minColWidth:androidx.compose.ui.unit.Dp) {
    val color=latencyColor(node.ping,testing=isTesting,failed=node.status==1)
    val label=uiText(if(isTesting)"测试中" else nodeTestLabel(node))
    val style=androidx.compose.ui.text.TextStyle(
        fontFamily=if(node.ping>0 || skinPalette.monoNumbers)androidx.compose.ui.text.font.FontFamily.Monospace else androidx.compose.ui.text.font.FontFamily.Default,
        fontSize=12.sp,
        fontFeatureSettings="tnum",
    )
    Box(
        Modifier.defaultMinSize(minWidth=minColWidth+12.dp,minHeight=48.dp)
            .testTag("node_latency_${node.id}")
            .clickable(enabled=enabled){vm.service.testNodes(listOf(node.id))}
            .padding(horizontal=6.dp),
        contentAlignment=Alignment.CenterEnd,
    ) {
        Text(label,style=style,color=color,maxLines=1)
    }
}
