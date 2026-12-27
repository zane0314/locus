package com.zane.zanebox.ui

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.indication
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.AccountTree
import androidx.compose.material.icons.outlined.ArrowDropDown
import androidx.compose.material.icons.outlined.Tune
import androidx.compose.material.icons.outlined.Dns
import androidx.compose.material.icons.outlined.PowerSettingsNew
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.painterResource
import com.zane.zanebox.R
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.toggleableState
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.viewinterop.AndroidView

@Composable internal fun HomeToolbar(state:Int,onPage:(Int)->Unit,onToggle:()->Unit) {
    Box(Modifier.fillMaxWidth().navigationBarsPadding().padding(bottom=4.dp).height(127.dp).testTag("home_toolbar")) {
        AndroidView(factory={ZaneHomeToolbar(it).apply{importantForAccessibility=android.view.View.IMPORTANT_FOR_ACCESSIBILITY_NO}},modifier=Modifier.fillMaxSize())
        BoxWithConstraints(Modifier.fillMaxSize()) {
            val sideWidth=maxOf(96f,48f*androidx.compose.ui.platform.LocalDensity.current.fontScale+16f).dp.coerceAtMost((maxWidth-120.dp)/2)
            listOf(1 to .2f,2 to .8f).forEach { (page,fraction)->
                Column(Modifier.offset(x=24.dp+(maxWidth-48.dp)*fraction-sideWidth/2,y=52.dp).size(width=sideWidth,height=58.dp)
                    .clickable{onPage(page)}.testTag("tab_$page").padding(top=4.dp),
                    horizontalAlignment=Alignment.CenterHorizontally,verticalArrangement=Arrangement.Center) {
                    Icon(painterResource(if(page==2)R.drawable.zb_ref_ic_baseline_tune_24 else R.drawable.zb_ref_ic_anybox_smart_routing),null,Modifier.size(26.dp))
                    Spacer(Modifier.height(3.dp))
                    Text(uiText(if(page==2)"设置" else "智能分流"),fontSize=12.sp,lineHeight=12.sp,maxLines=1,
                        style=androidx.compose.ui.text.TextStyle(platformStyle=androidx.compose.ui.text.PlatformTextStyle(includeFontPadding=false)))
                }
            }
        }
        val label=uiText(listOf("连接","连接中…","断开","断开中…","连接").getOrElse(state){"同步中"})
        val description=uiText("代理开关")+"："+label
        Box(Modifier.align(Alignment.TopCenter).offset(y=10.dp).size(82.dp).testTag("connect_toggle")
            .semantics{contentDescription=description}.clip(CircleShape).clickable(enabled=state!=1 && state!=3,onClick=onToggle)) {
            AndroidView(factory={ZanePowerButton(it).apply{isClickable=false;isFocusable=false}},update={it.render(state,false)},modifier=Modifier.fillMaxSize())
        }
        Text(label,Modifier.align(Alignment.TopCenter).offset(y=92.dp).testTag("tab_0").clickable(enabled=state!=1 && state!=3,onClick=onToggle),fontSize=12.sp,lineHeight=16.sp)
    }
}

@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable internal fun HomeGroupChip(text:String,selected:Boolean,onClick:()->Unit,onLongClick:(()->Unit)?=null,active:Boolean=true,modifier:Modifier=Modifier) {
    val linear=skinPalette.name!="prism"
    val view=LocalView.current
    val interaction=remember { MutableInteractionSource() }
    val shape=if(linear)MaterialTheme.shapes.extraSmall else MaterialTheme.shapes.medium
    val targetBorderColor=when {
        !linear -> Color.Transparent
        selected && skinPalette.name=="miro" -> skinPrimary
        selected -> skinPrimary.copy(alpha=.75f)
        else -> skinDivider
    }
    val targetContainer=when {
        selected && linear -> skinPalette.chipSelectedBg
        selected -> MaterialTheme.colorScheme.primaryContainer
        linear -> skinSurface
        else -> MaterialTheme.colorScheme.surface
    }
    val targetText=when {
        selected && linear -> skinOnSurface
        linear -> skinSecondaryText
        else -> MaterialTheme.colorScheme.onSurface
    }
    val borderColor by animateColorAsState(targetBorderColor,ZaneMotion.fastEffects(),label="chipBorder")
    val containerColor by animateColorAsState(targetContainer,ZaneMotion.fastEffects(),label="chipBg")
    val textColor by animateColorAsState(targetText,ZaneMotion.fastEffects(),label="chipText")
    Surface(color=containerColor,
        shape=shape,
        border=if(linear)BorderStroke(1.dp,borderColor) else null,
        modifier=modifier.pressScale(interaction,enabled=linear)
            .clip(shape)
            .semantics{this.selected=selected}
            .alpha(if(active)1f else .45f)
            .combinedClickable(
                interactionSource=interaction,
                indication=ripple(),
                onClick=onClick,
                onLongClick=onLongClick?.let { handler -> { performLocusHaptic(view,LocusHaptic.LONG_PRESS);handler() } },
            )) {
        Box(Modifier.heightIn(min=if(linear)36.dp else 0.dp),contentAlignment=Alignment.Center){
            Text(text,Modifier.padding(horizontal=12.dp,vertical=7.dp),fontSize=12.sp,lineHeight=16.sp,maxLines=1,
                color=textColor,
                fontWeight=if(selected)FontWeight.Medium else FontWeight.Normal)
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable internal fun HomeQuickControlsRow(
    routeMode:String,
    onSelectRouteMode:((String)->Unit)?=null,
    blockWebRtc:Boolean=false,
    onToggleWebRtc:((Boolean)->Unit)?=null,
    enabled:Boolean=true,
    modifier:Modifier=Modifier,
) {
    val routeModes=listOf("rule" to "规则","global" to "全局","direct" to "直连")
    val currentRouteLabel=routeModes.firstOrNull { it.first.equals(routeMode,ignoreCase=true) }?.second ?: "规则"
    var routeMenuOpen by remember { mutableStateOf(false) }
    val routeActive=routeMode=="global"
    val routeBg by animateColorAsState(if(routeActive)skinPalette.chipSelectedBg else skinSurfaceElevated,ZaneMotion.fastEffects(),label="routePillBg")
    val routeBorder by animateColorAsState(if(routeActive)skinPrimary.copy(alpha=.75f) else skinDivider,ZaneMotion.fastEffects(),label="routePillBorder")
    val webrtcBg by animateColorAsState(if(blockWebRtc)skinPalette.chipSelectedBg else skinSurfaceElevated,ZaneMotion.fastEffects(),label="webrtcPillBg")
    val webrtcBorder by animateColorAsState(if(blockWebRtc)skinPrimary.copy(alpha=.75f) else skinDivider,ZaneMotion.fastEffects(),label="webrtcPillBorder")
    val webrtcDot by animateColorAsState(if(blockWebRtc)skinSuccess else skinSecondaryText,ZaneMotion.fastEffects(),label="webrtcDot")
    val routeInteraction=remember { MutableInteractionSource() }
    val webrtcInteraction=remember { MutableInteractionSource() }
    val pillShape=MaterialTheme.shapes.extraSmall

    FlowRow(
        modifier=modifier.fillMaxWidth(),
        horizontalArrangement=Arrangement.spacedBy(8.dp),
        verticalArrangement=Arrangement.spacedBy(2.dp),
    ) {
        if(onSelectRouteMode!=null) {
            val routeDescription=uiText("路由模式")+"："+uiText(currentRouteLabel)
            Box {
                Box(
                    modifier=Modifier.defaultMinSize(minWidth=48.dp,minHeight=48.dp)
                        .clickable(enabled=enabled,interactionSource=routeInteraction,indication=null,role=Role.DropdownList) { routeMenuOpen=true }
                        .semantics { contentDescription=routeDescription }
                        .testTag("home_routing_mode_switcher"),
                    contentAlignment=Alignment.CenterStart,
                ) {
                    Surface(
                        color=routeBg,
                        shape=pillShape,
                        border=BorderStroke(1.dp,routeBorder),
                        modifier=Modifier.pressScale(routeInteraction,enabled=enabled).clip(pillShape).indication(routeInteraction,ripple()),
                    ) {
                        Row(
                            Modifier.heightIn(min=32.dp).padding(start=9.dp,end=5.dp,top=4.dp,bottom=4.dp),
                            verticalAlignment=Alignment.CenterVertically,
                        ) {
                            Icon(Icons.Outlined.AccountTree,null,Modifier.size(14.dp),tint=if(routeActive)skinOnSurface else skinSecondaryText)
                            Spacer(Modifier.width(5.dp))
                            Text(
                                uiText(currentRouteLabel),
                                fontSize=12.sp,
                                lineHeight=16.sp,
                                fontWeight=FontWeight.Medium,
                                color=skinOnSurface,
                                maxLines=1,
                                overflow=TextOverflow.Ellipsis,
                            )
                            Icon(Icons.Outlined.ArrowDropDown,null,Modifier.size(16.dp),tint=skinSecondaryText)
                        }
                    }
                }
                DropdownMenu(expanded=routeMenuOpen,onDismissRequest={routeMenuOpen=false}) {
                    routeModes.forEach { (id,modeLabel) ->
                        val isActive=routeMode.equals(id,ignoreCase=true)
                        DropdownMenuItem(
                            text={Text(uiText(modeLabel),fontWeight=if(isActive)FontWeight.SemiBold else FontWeight.Normal)},
                            onClick={routeMenuOpen=false;onSelectRouteMode(id)},
                            modifier=Modifier.testTag("routing_mode_chip_$id"),
                        )
                    }
                }
            }
        }
        if(onToggleWebRtc!=null) {
            val webrtcLabel=uiText(if(blockWebRtc)"WebRTC 屏蔽" else "WebRTC 放行")
            Box(
                modifier=Modifier.defaultMinSize(minWidth=48.dp,minHeight=48.dp)
                    .clickable(enabled=enabled,interactionSource=webrtcInteraction,indication=null,role=Role.Switch) { onToggleWebRtc(!blockWebRtc) }
                    .semantics {
                        toggleableState=ToggleableState(blockWebRtc)
                        contentDescription=webrtcLabel
                    }
                    .testTag("home_webrtc_toggle"),
                contentAlignment=Alignment.CenterStart,
            ) {
                Surface(
                    color=webrtcBg,
                    shape=pillShape,
                    border=BorderStroke(1.dp,webrtcBorder),
                    modifier=Modifier.pressScale(webrtcInteraction,enabled=enabled).clip(pillShape).indication(webrtcInteraction,ripple()),
                ) {
                    Row(
                        Modifier.heightIn(min=32.dp).padding(horizontal=10.dp,vertical=4.dp),
                        verticalAlignment=Alignment.CenterVertically,
                    ) {
                        Surface(color=webrtcDot,shape=CircleShape,modifier=Modifier.size(7.dp)) {}
                        Spacer(Modifier.width(6.dp))
                        Text(
                            webrtcLabel,
                            fontSize=12.sp,
                            lineHeight=16.sp,
                            fontWeight=if(blockWebRtc)FontWeight.SemiBold else FontWeight.Medium,
                            color=skinOnSurface,
                            maxLines=1,
                            overflow=TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        }
    }
}

@Composable internal fun WhiteConnectionCard(
    selected:String,
    subtitle:String,
    state:Int,
    serviceMode:String,
    routeMode:String,
    onToggle:()->Unit,
    proxyCore:String="sing-box",
    onSelectCore:((String)->Unit)?=null,
    coreStatuses:Map<String,com.zane.zanebox.core.ExtraCoreStatus> = emptyMap(),
    onSelectRouteMode:((String)->Unit)?=null,
    blockWebRtc:Boolean=false,
    onToggleWebRtc:((Boolean)->Unit)?=null,
) {
    val view=LocalView.current
    var previousState by remember { mutableIntStateOf(state) }
    LaunchedEffect(state) {
        if(previousState==1 && state==2) performLocusHaptic(view,LocusHaptic.CONFIRM)
        else if(previousState!=4 && state==4) performLocusHaptic(view,LocusHaptic.REJECT)
        previousState=state
    }
    val status=uiText(listOf("代理未连接","连接中…","代理已连接","断开中…","连接失败").getOrElse(state){"同步中"})
    val action=uiText(listOf("连接","连接中…","断开","断开中…","重试连接").getOrElse(state){"同步中"})
    val description=uiText("代理开关")+"："+action
    val targetDotColor=when(state) {
        2->skinSuccess
        1,3->skinPrimary
        4->skinError
        else->skinPalette.textTertiary
    }
    val dotColor by animateColorAsState(targetDotColor,ZaneMotion.fastEffects(),label="statusDot")
    val targetBorderColor=when {
        state==2 -> skinSuccess.copy(alpha=.55f)
        state==4 -> skinError.copy(alpha=.55f)
        skinPalette.name=="linear" || skinPalette.name=="soot" || skinPalette.name=="raycast" -> skinPalette.hairlineStrong.copy(alpha=.65f)
        else -> skinDivider
    }
    val cardBorderColor by animateColorAsState(targetBorderColor,ZaneMotion.fastEffects(),label="cardBorder")
    val cores=listOf("sing-box" to "sing-box","xray" to "Xray","mihomo" to "mihomo")
    val currentCoreLabel=cores.firstOrNull { it.first.equals(proxyCore,ignoreCase=true) }?.second ?: proxyCore
    var coreMenuOpen by remember { mutableStateOf(false) }
    val topSheen=if(skinPalette.dark) Color.White.copy(alpha=.06f) else Color.Transparent

    Surface(
        modifier=Modifier.fillMaxWidth().testTag("white_connection_card").drawWithContent {
            drawContent()
            if(topSheen.alpha>0f) {
                val inset=12.dp.toPx()
                drawLine(topSheen,Offset(inset,1.dp.toPx()),Offset(size.width-inset,1.dp.toPx()),strokeWidth=1.dp.toPx())
            }
        },
        shape=MaterialTheme.shapes.large,
        color=MaterialTheme.colorScheme.surface,
        border=BorderStroke(1.dp,cardBorderColor),
    ) {
        val hasQuickControls=onSelectRouteMode!=null || onToggleWebRtc!=null
        Column(
            Modifier.padding(
                start=14.dp,
                end=14.dp,
                top=12.dp,
                bottom=if(hasQuickControls)6.dp else 12.dp,
            ),
            verticalArrangement=Arrangement.spacedBy(8.dp),
        ) {
            Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.SpaceBetween) {
                Row(verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(7.dp)) {
                    Surface(color=dotColor,shape=CircleShape,modifier=Modifier.size(8.dp)) {}
                    Text(status,fontSize=12.sp,fontWeight=FontWeight.Medium,
                        color=if(state==2)skinSuccess else if(state==4)skinError else skinSecondaryText,
                        modifier=Modifier.testTag("connection_status"))
                }
                if(subtitle.isNotBlank())Surface(color=skinSurfaceElevated,
                    border=BorderStroke(.5.dp,skinDivider),
                    shape=MaterialTheme.shapes.extraSmall) {
                    Text(subtitle,modifier=Modifier.padding(horizontal=7.dp,vertical=2.dp),fontSize=11.sp,
                        fontFamily=FontFamily.Monospace,color=skinSecondaryText,maxLines=1,overflow=TextOverflow.Ellipsis)
                }
            }
            Text(selected,fontFamily=MaterialTheme.typography.titleLarge.fontFamily,fontSize=17.sp,lineHeight=22.sp,
                fontWeight=FontWeight.SemiBold,maxLines=1,overflow=TextOverflow.Ellipsis,modifier=Modifier.testTag("home_selected_node"))
            Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(8.dp)) {
                Row(Modifier.weight(1f),verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(8.dp)) {
                    val modeSummary=if(onSelectRouteMode!=null) uiText(if(serviceMode=="vpn")"VPN 模式" else "本地代理")
                        else uiText(if(serviceMode=="vpn")"VPN 模式" else "本地代理")+" · "+uiText(when(routeMode){"global"->"全局";"direct"->"直连";else->"智能分流"})
                    Text(modeSummary,
                        fontSize=12.sp,color=skinSecondaryText,maxLines=1,overflow=TextOverflow.Ellipsis,modifier=Modifier.weight(1f,fill=false))
                    if(com.zane.zanebox.core.CoreFeatureFlags.MULTI_CORE_UI_ENABLED && onSelectCore!=null) {
                        Box {
                            Surface(
                                color=skinSurfaceElevated,
                                shape=MaterialTheme.shapes.extraSmall,
                                border=BorderStroke(1.dp,skinDivider),
                                modifier=Modifier.clip(MaterialTheme.shapes.extraSmall)
                                    .clickable(enabled=state!=1 && state!=3){coreMenuOpen=true}
                                    .testTag("core_switcher"),
                            ) {
                                Row(Modifier.heightIn(min=28.dp).padding(start=8.dp,end=4.dp),verticalAlignment=Alignment.CenterVertically) {
                                    Text(currentCoreLabel,fontSize=11.sp,fontFamily=FontFamily.Monospace,fontWeight=FontWeight.Medium,color=skinOnSurface,maxLines=1)
                                    Icon(Icons.Outlined.ArrowDropDown,null,Modifier.size(16.dp),tint=skinSecondaryText)
                                }
                            }
                            DropdownMenu(expanded=coreMenuOpen,onDismissRequest={coreMenuOpen=false}) {
                                cores.forEach { (id,coreLabel) ->
                                    val isActive=proxyCore.equals(id,ignoreCase=true)
                                    val badge=extraCoreStateBadge(id,coreStatuses)
                                    DropdownMenuItem(
                                        text={
                                            Row(
                                                verticalAlignment=Alignment.CenterVertically,
                                                horizontalArrangement=Arrangement.spacedBy(8.dp),
                                            ) {
                                                Text(coreLabel,fontFamily=FontFamily.Monospace,fontWeight=if(isActive)FontWeight.SemiBold else FontWeight.Normal)
                                                Text(badge,fontSize=11.sp,color=skinSecondaryText)
                                            }
                                        },
                                        onClick={coreMenuOpen=false;onSelectCore(id)},
                                        modifier=Modifier.testTag("core_chip_$id"),
                                    )
                                }
                            }
                        }
                    }
                }
                val isConnected=state==2
                val btnContainer by animateColorAsState(if(isConnected)skinSurfaceElevated else skinPrimary,ZaneMotion.fastEffects(),label="connectBtnBg")
                val btnContent by animateColorAsState(if(isConnected)skinOnSurface else skinPalette.onPrimary,ZaneMotion.fastEffects(),label="connectBtnFg")
                val btnInteraction=remember { MutableInteractionSource() }
                Button(
                    onClick=onToggle,
                    enabled=state!=1 && state!=3,
                    interactionSource=btnInteraction,
                    shape=MaterialTheme.shapes.small,
                    border=if(isConnected)BorderStroke(1.dp,skinPalette.hairlineStrong) else null,
                    contentPadding=PaddingValues(horizontal=14.dp,vertical=8.dp),
                    colors=ButtonDefaults.buttonColors(containerColor=btnContainer,contentColor=btnContent),
                    modifier=Modifier.heightIn(min=40.dp).pressScale(btnInteraction).testTag("connect_toggle").semantics{contentDescription=description},
                ) {
                    Icon(Icons.Outlined.PowerSettingsNew,null,Modifier.size(16.dp))
                    Spacer(Modifier.width(6.dp))
                    AnimatedContent(
                        targetState=action,
                        transitionSpec={
                            (fadeIn(ZaneMotion.fastEffects()) + slideInVertically(ZaneMotion.fastSpatial()){ it / 3 })
                                .togetherWith(fadeOut(ZaneMotion.fastEffects()) + slideOutVertically(ZaneMotion.fastSpatial()){ -it / 3 })
                                .using(SizeTransform(clip=false))
                        },
                        label="connectLabel",
                    ) { labelText ->
                        Text(labelText,fontSize=14.sp,fontWeight=FontWeight.SemiBold,maxLines=1)
                    }
                }
            }
            if(hasQuickControls) {
                HomeQuickControlsRow(
                    routeMode=routeMode,
                    onSelectRouteMode=onSelectRouteMode,
                    blockWebRtc=blockWebRtc,
                    onToggleWebRtc=onToggleWebRtc,
                    enabled=state!=1 && state!=3,
                )
            }
        }
    }
}

@Composable internal fun WhiteNavigation(page:Int,onPage:(Int)->Unit) {
    Surface(color=skinSurface) {
        Column { HorizontalDivider(thickness=1.dp,color=skinDivider)
            Row(Modifier.fillMaxWidth().navigationBarsPadding().padding(horizontal=6.dp,vertical=2.dp)) {
                listOf("节点" to Icons.Outlined.Dns,"智能分流" to Icons.Outlined.AccountTree,"设置" to Icons.Outlined.Tune).forEachIndexed { index,(label,icon)->
                    val selectedTab=page==index
                    val activeTint=if(skinPalette.name=="linear")skinPrimaryDark else skinPrimary
                    val targetPill=if(selectedTab && skinPalette.name=="miro")skinIconTile else if(selectedTab)skinSurfaceElevated else Color.Transparent
                    val pillColor by animateColorAsState(targetPill,ZaneMotion.fastEffects(),label="navPill")
                    val contentTint by animateColorAsState(if(selectedTab)activeTint else skinSecondaryText,ZaneMotion.fastEffects(),label="navTint")
                    val interaction=remember { MutableInteractionSource() }
                    Box(
                        Modifier.weight(1f)
                            .semantics{selected=selectedTab;role=Role.Tab}
                            .clickable(interactionSource=interaction,indication=null){onPage(index)}
                            .testTag(if(index==0)"home_tab" else "tab_$index"),
                        contentAlignment=Alignment.Center,
                    ) {
                        Column(Modifier.heightIn(min=51.dp).padding(vertical=3.dp,horizontal=2.dp),horizontalAlignment=Alignment.CenterHorizontally,verticalArrangement=Arrangement.spacedBy(2.dp)) {
                            Surface(
                                color=pillColor,
                                shape=MaterialTheme.shapes.extraSmall,
                                modifier=Modifier.clip(MaterialTheme.shapes.extraSmall).indication(interaction,ripple()),
                            ) {
                                Icon(icon,null,Modifier.padding(horizontal=12.dp,vertical=3.dp).size(20.dp),tint=contentTint)
                            }
                            Text(uiText(label),fontSize=12.sp,lineHeight=15.sp,fontWeight=if(selectedTab)FontWeight.Medium else FontWeight.Normal,color=contentTint,maxLines=1)
                        }
                    }
                }
            }
        }
    }
}
