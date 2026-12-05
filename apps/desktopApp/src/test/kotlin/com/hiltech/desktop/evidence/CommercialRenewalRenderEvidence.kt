package com.hiltech.desktop.evidence

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Surface
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.dp
import com.hiltech.shared.core.CommercialDealWorkspaceSection
import com.hiltech.shared.core.CommercialDealWorkspaceState
import com.hiltech.shared.core.commercial.CommercialDealDetailDto
import com.hiltech.shared.core.commercial.CommercialOpportunityDetailDto
import com.hiltech.shared.core.commercial.CommercialRenewalLinkDto
import com.hiltech.shared.core.commercial.CommercialRenewalSourceDto
import com.hiltech.shared.core.design.HiltechLanguage
import com.hiltech.shared.core.design.HiltechLanguageProvider
import com.hiltech.shared.core.design.HiltechOperationalTheme
import kotlinx.coroutines.runBlocking
import org.jetbrains.skia.EncodedImageFormat
import java.nio.file.Files
import java.nio.file.Path

@OptIn(ExperimentalComposeUiApi::class)
fun main() = runBlocking {
    val output = Path.of(System.getenv("HILTECH_COMMERCIAL_RENEWAL_EVIDENCE_DIR") ?: "build/reports/commercial-renewal")
    Files.createDirectories(output)
    for (width in listOf(420, 1080)) {
        for (language in HiltechLanguage.entries) {
            val arabic = language == HiltechLanguage.Arabic
            val title = if (arabic) "صيانة أنظمة الموقع" else "Site systems maintenance"
            val earlierTitle = if (arabic) "محاولة تجديد سابقة" else "Earlier renewal"
            val deal = CommercialDealDetailDto(
                opportunity = CommercialOpportunityDetailDto("source", title, "AWARDED", 4, "DIRECT", "client"),
                renewalSources = listOf(CommercialRenewalSourceDto("contract", "SV-041", "2027-02-28", true)),
                renewals = listOf(CommercialRenewalLinkDto("earlier", earlierTitle, "WITHDRAWN", "SV-041")),
            )
            var opened: String? = null
            var created: Triple<String, String, String?>? = null
            val scene = ImageComposeScene(width, 980, coroutineContext = coroutineContext) {
                HiltechLanguageProvider(language) {
                    HiltechOperationalTheme(dark = false) {
                        Surface(Modifier.fillMaxSize().padding(16.dp)) {
                            CommercialDealWorkspaceSection(
                                state = CommercialDealWorkspaceState(enabled = true, canWrite = true, deal = deal),
                                onRefresh = {},
                                onAction = { error("Unexpected commercial command") },
                                onOpenLinkedOpportunity = { opened = it },
                                onCreateRenewal = { contract, name, date -> created = Triple(contract, name, date) },
                            )
                        }
                    }
                }
            }
            try {
                scene.render().close()
                scene.node(if (arabic) "العقود" else "Contracts").config[SemanticsActions.OnClick].action!!.invoke()
                scene.render().close()
                scene.node(earlierTitle).config[SemanticsActions.OnClick].action!!.invoke()
                check(opened == "earlier")
                scene.node(if (arabic) "فتح فرصة تجديد" else "Start a renewal").config[SemanticsActions.OnClick].action!!.invoke()
                scene.render().close()
                scene.nodes().single { it.config.getOrNull(SemanticsActions.SetText) != null }
                    .config[SemanticsActions.SetText].action!!.invoke(androidx.compose.ui.text.AnnotatedString(title))
                val path = output.resolve("renewal-${language.code}-$width.png")
                scene.render().use { image ->
                    requireNotNull(image.encodeToData(EncodedImageFormat.PNG)).use { png -> Files.write(path, png.bytes) }
                }
                check(Files.size(path) > 0)
                scene.node(if (arabic) "حفظ فرصة التجديد" else "Create renewal opportunity")
                    .config[SemanticsActions.OnClick].action!!.invoke()
                check(created == Triple("contract", title, null))
            } finally {
                scene.close()
            }
        }
    }
    println("HILTECH_COMMERCIAL_RENEWAL_RENDER_PASS")
}

@OptIn(ExperimentalComposeUiApi::class)
private fun ImageComposeScene.node(label: String): SemanticsNode =
    nodes().first { node ->
        node.config.getOrNull(SemanticsProperties.Text)?.any { it.text == label } == true &&
            node.config.getOrNull(SemanticsActions.OnClick) != null
    }

@OptIn(ExperimentalComposeUiApi::class)
private fun ImageComposeScene.nodes(): Sequence<SemanticsNode> {
    fun descendants(node: SemanticsNode): Sequence<SemanticsNode> =
        sequenceOf(node) + node.children.asSequence().flatMap(::descendants)
    return semanticsOwners.asSequence().flatMap { descendants(it.rootSemanticsNode) }
}
