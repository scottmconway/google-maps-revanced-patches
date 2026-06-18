package app.revanced.patches.maps.net

import app.revanced.patcher.patch.resourcePatch
import org.w3c.dom.Element

/** The app's network security configuration (referenced from the manifest). */
private const val NETWORK_SECURITY_CONFIG = "res/xml/network_security_config.xml"

/**
 * Makes the app trust user-installed CA certificates so it can be MITM-proxied
 * (e.g. through BurpSuite) for traffic analysis.
 *
 * The stock config (`<network-security-config />`) is empty, which on modern
 * Android means only system CAs are trusted - so a user-installed proxy CA (Burp)
 * is rejected and interception fails. This patch rewrites the config to trust both
 * system and user trust anchors:
 *
 * ```
 * <network-security-config>
 *   <base-config cleartextTrafficPermitted="true">
 *     <trust-anchors>
 *       <certificates src="system" />
 *       <certificates src="user" />
 *     </trust-anchors>
 *   </base-config>
 * </network-security-config>
 * ```
 *
 * There are no certificate pin-sets in the stock config, so trusting the user store
 * is sufficient for the Java / OkHttp stacks and for the Android `HttpEngine`-backed
 * Cronet path (which honours the network security config). NOTE: a self-contained
 * native Cronet, if used, may ignore this; if Burp still cannot read some traffic,
 * disabling QUIC / forcing the Java fallback is the next step.
 *
 * Diagnostic / analysis patch - NOT applied with the default ad-removal module; see
 * the `module-net` build target. Do not ship this in a daily-driver build: trusting
 * user CAs weakens TLS security.
 *
 * Tested against com.google.android.apps.maps 26.21.03.
 */
@Suppress("unused")
val allowUserCertificatesPatch =
    resourcePatch(
        name = "Allow user certificates",
        description = "Trusts user-installed CAs so the app can be MITM-proxied (e.g. BurpSuite).",
    ) {
        compatibleWith("com.google.android.apps.maps")

        apply {
            document(NETWORK_SECURITY_CONFIG).use { document ->
                val root = document.documentElement // <network-security-config>

                // Reuse an existing <base-config> if present, else create one.
                val baseConfigs = root.getElementsByTagName("base-config")
                val baseConfig =
                    if (baseConfigs.length > 0) {
                        baseConfigs.item(0) as Element
                    } else {
                        (document.createElement("base-config")).also { root.appendChild(it) }
                    }
                baseConfig.setAttribute("cleartextTrafficPermitted", "true")

                val trustAnchorsList = baseConfig.getElementsByTagName("trust-anchors")
                val trustAnchors =
                    if (trustAnchorsList.length > 0) {
                        trustAnchorsList.item(0) as Element
                    } else {
                        (document.createElement("trust-anchors")).also { baseConfig.appendChild(it) }
                    }

                // Ensure both system and user certificate sources are trusted.
                val existingSources =
                    trustAnchors.getElementsByTagName("certificates").let { nodes ->
                        (0 until nodes.length).map { (nodes.item(it) as Element).getAttribute("src") }.toSet()
                    }
                listOf("system", "user").forEach { src ->
                    if (src !in existingSources) {
                        val certificates = document.createElement("certificates")
                        certificates.setAttribute("src", src)
                        trustAnchors.appendChild(certificates)
                    }
                }
            }
        }
    }
