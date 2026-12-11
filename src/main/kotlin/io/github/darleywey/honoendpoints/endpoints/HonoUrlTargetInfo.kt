package io.github.darleywey.honoendpoints.endpoints

import com.intellij.microservices.url.Authority
import com.intellij.microservices.url.HTTP_SCHEMES
import com.intellij.microservices.url.LOCALHOST
import com.intellij.microservices.url.UrlPath
import com.intellij.microservices.url.UrlTargetInfo
import com.intellij.psi.PsiElement
import io.github.darleywey.honoendpoints.model.HonoEndpoint

class HonoUrlTargetInfo internal constructor(
    private val fullPath: String,
    override val methods: Set<String>,
    private val target: PsiElement,
    private val endpointSource: PsiElement?,
) : UrlTargetInfo {
    constructor(endpoint: HonoEndpoint) : this(endpoint.path, setOf(endpoint.method), endpoint.target, endpoint.source)

    // The HTTP Client converts one method per UrlTargetInfo into an editable request.
    internal fun requestTargets(): List<HonoUrlTargetInfo> =
        if (methods.size == 1) listOf(this) else methods.map { HonoUrlTargetInfo(fullPath, setOf(it), target, endpointSource) }

    override val schemes: List<String> = HTTP_SCHEMES
    override val authorities: List<Authority> = listOf(Authority.Exact("$LOCALHOST:3000"))
    override val path: UrlPath = UrlPath.fromExactString(fullPath)
    override val source: String = (endpointSource ?: target).containingFile?.name.orEmpty()
    override val documentationPsiElement: PsiElement?
        get() = if (endpointSource != null && endpointSource.isValid && target.isValid) {
            HonoEndpointDocumentation.documentationElement(endpointSource).takeIf { it.isValid }
        } else {
            null
        }

    override fun resolveToPsiElement(): PsiElement? =
        target.takeIf { it.isValid }
}
