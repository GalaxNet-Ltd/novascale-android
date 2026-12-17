// Copyright (C) 2026 NovaScale contributors
// SPDX-License-Identifier: Apache-2.0
package cc.galaxnet.novascale.terminalfeature

import cc.galaxnet.novascale.browser.browserUrl
import java.net.URI
import java.net.URISyntaxException

/** Remote output is untrusted. Only the three supported kinds can initiate an action. */
internal class TerminalLinkTarget private constructor(
    val kind: Kind,
    val raw: String,
    val host: String? = null,
    val path: String? = null,
) {
    enum class Kind { WEB, MAIL, FILE, COPY_ONLY }

    fun browserAddress(): String? =
        if (kind == Kind.WEB) runCatching { browserUrl(raw) }.getOrNull() else null

    class SftpDestination(val address: String, val needsConfirmation: Boolean)

    // Shells often advertise their system hostname while SSH uses a tailnet name.
    // The authority only determines whether the user must confirm the SSH host.
    fun sftpDestination(verifiedAddress: String?, aliases: List<String>): SftpDestination? {
        if (kind != Kind.FILE || verifiedAddress.isNullOrBlank()) return null
        val name = host?.trimEnd('.')
        val matches = name == null || name.equals("localhost", true) || (aliases + verifiedAddress).any {
            it.trimEnd('.').trim('[', ']').equals(name.trim('[', ']'), true)
        }
        return SftpDestination(verifiedAddress, needsConfirmation = !matches)
    }

    companion object {
        private val schemePattern = Regex("[A-Za-z][A-Za-z0-9+.-]*")
        private fun unsafe(value: String) = value.any {
            it.isISOControl() || it.category == CharCategory.FORMAT ||
                it == '\u2028' || it == '\u2029' || it == '\uFFFD'
        }

        fun parse(raw: String): TerminalLinkTarget? {
            if (raw.length !in 1..4096 || raw.toByteArray().size > 4096 || unsafe(raw)) return null
            val scheme = raw.substringBefore(':', "")
            if (!schemePattern.matches(scheme)) return null
            val kind = when (scheme.lowercase()) {
                "http", "https" -> Kind.WEB
                "mailto" -> Kind.MAIL
                "file" -> Kind.FILE
                else -> return TerminalLinkTarget(Kind.COPY_ONLY, raw)
            }
            val uri = try { URI(raw) } catch (_: URISyntaxException) { return null }
            if (uri.rawUserInfo != null || unsafe(uri.schemeSpecificPart) || unsafe(uri.fragment.orEmpty())) return null
            val host = uri.host
            if (uri.rawAuthority != null && (host.isNullOrBlank() || uri.rawAuthority.endsWith(':'))) return null
            return when (kind) {
                Kind.WEB -> {
                    if (host.isNullOrBlank() || uri.port != -1 && uri.port !in 1..65535) return null
                    TerminalLinkTarget(kind, raw, host)
                }
                Kind.MAIL -> {
                    if (!uri.isOpaque || uri.schemeSpecificPart.substringBefore('?').isBlank()) return null
                    TerminalLinkTarget(kind, raw)
                }
                Kind.FILE -> {
                    val path = uri.path ?: return null
                    if (uri.port != -1 || uri.query != null || !path.startsWith('/') ||
                        path.startsWith("//") || path.endsWith(' ') || path.split('/').any { it == ".." || it == "." }) return null
                    TerminalLinkTarget(kind, raw, host, path.trimEnd('/').ifEmpty { "/" })
                }
                Kind.COPY_ONLY -> null
            }
        }
    }
}
