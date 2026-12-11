package com.zane.zanebox

import com.zane.zanebox.data.AppData
import com.zane.zanebox.ui.*
import org.junit.Assert.*
import org.junit.Test

class UiTranslationRepairTest {
    @Test fun englishSettingsCoverTitlesSummariesAndChoices() {
        val sections=preferenceSections(AppData())
        val labels=sections.map {it.first}+sections.flatMap {(_,preferences)->preferences.flatMap { p->
            listOf(p.title,p.availability)+if(p.key in setOf("uiSkin","appLanguage"))emptyList() else p.choices.map {it.second}
        }}+preferenceAppearance.values.flatMap {listOf(it.title,it.summary)}
        val smartAndSettings=listOf("添加自定义应用组","智能应用路由依赖 VPN 模式。","删除自定义应用组？","添加域名规则","编辑域名规则","暂无应用流量数据","暂无活动连接","更新时强制解析服务器 IP","自动选择 · %s 个节点","规则自动更新间隔","连接后检查规则","应用分流","分流规则","自定义规则 · %s 条","批量编辑文本","删除规则源","确定","屏蔽 WebRTC","WebRTC 屏蔽","WebRTC 放行","内核下载镜像","附加内核管理","内置","已下载","未下载","下载中","开始下载","重试","内核下载完成","已取消内核下载","内核下载失败","内核正在下载中","内核正在下载，请先取消下载后再删除","停止代理超时，已中止删除内核","删除内核失败，请重试","内核已删除","内核已删除，已回切 sing-box","不支持的附加内核","下载失败：HTTP %s","下载响应为空","内核压缩包超过 128 MiB 限制","内核压缩包 SHA-256 校验失败，已拒绝安装","解压后的内核大小与清单不符，已拒绝安装","解压后的内核 SHA-256 校验失败，已拒绝安装","请输入有效的 http/https 镜像地址","仅允许 http/https 地址且不可包含凭据","无法将内核文件设为只读 (0444)","无法创建内核目录","下载 %s 内核","压缩包约 %s（解压后 %s），下载校验通过后自动切换生效。","将通过当前代理（127.0.0.1:%s）下载","将直接连接下载","正在下载并校验… %s / %s","已下载 · %s","未下载 · 压缩包 %s","删除 %s 内核？若当前正在使用，将先停止连接并回切至 sing-box。","正在下载 %s…")
        for(label in labels+smartAndSettings)assertFalse("English translation missing: $label",translateText(label,"en").any {it in '\u4e00'..'\u9fff'})
    }

    @Test fun dynamicLabelsTranslateTheTemplateAndPreserveUserValues() {
        val name="设置 %s https://example.test/中文"
        assertEquals("https://example.test/%20%s",translateText("https://example.test/%20%s","en",*emptyArray<Any?>()))
        assertEquals("Current: $name · Test every 10 minutes",translateText("当前：%s · 每 10 分钟测速","en",name))
        assertEquals("Replace the current configuration with $name?",translateText("将用 %s 替换当前配置。","en",name))
        assertEquals("Permanently delete $name? This cannot be undone.",translateText("将永久删除 %s，此操作不可撤销。","en",name))
        assertEquals("用户应用 %s：此规则格式暂不支持 USER-AGENT；该类条目保留但不参与匹配，其余有效规则仍生效",com.zane.zanebox.config.ConfigBuilder.ruleCompatibilityWarnings("用户应用 %s","USER-AGENT,*fixture*").single())
        val warning=com.zane.zanebox.config.ConfigBuilder.ruleCompatibilityWarnings("用户应用 %s","USER-AGENT,*fixture*"){service,type->translateText("%s：此规则格式暂不支持 %s；该类条目保留但不参与匹配，其余有效规则仍生效","en",service,type)}.single()
        assertEquals("用户应用 %s: USER-AGENT rules are not supported. These entries are preserved but excluded from matching; other valid rules remain active.",warning)
        assertEquals("Delete 3 nodes?",translateText("删除 %s 个节点？","en",3))
        assertEquals("2 nodes · Basic group",translateText("%s 个节点 · %s","en",2,translateText("基础分组","en")))
    }
}
