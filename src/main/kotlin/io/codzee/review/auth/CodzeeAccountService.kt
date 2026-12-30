package io.codzee.review.auth

import com.intellij.credentialStore.CredentialAttributes
import com.intellij.credentialStore.Credentials
import com.intellij.credentialStore.generateServiceName
import com.intellij.ide.BrowserUtil
import com.intellij.ide.passwordSafe.PasswordSafe
import com.intellij.openapi.application.ApplicationInfo
import com.intellij.openapi.application.ApplicationNamesInfo
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.util.net.JdkProxyProvider
import com.intellij.util.net.ssl.CertificateManager
import io.codzee.review.api.CodzeeApi
import io.codzee.review.api.DEFAULT_API_URL
import io.codzee.review.api.JdkSender
import io.codzee.review.api.apiBase
import io.codzee.review.review.forgetConsent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import java.net.InetAddress

/** The signed-in account, shared by every open project in this IDE. */
@Service(Service.Level.APP)
class CodzeeAccountService(scope: CoroutineScope) {
    // For development only, and only https or this machine (see apiBase).
    private val base = apiBase(System.getProperty("codzee.api.url"))

    val api: CodzeeApi by lazy {
        CodzeeApi(base, pluginVersion(), JdkSender {
            val proxy = JdkProxyProvider.getInstance()
            proxy(proxy.proxySelector)
            authenticator(proxy.authenticator)
            sslContext(CertificateManager.getInstance().sslContext)
        })
    }

    val controller: AccountController by lazy {
        AccountController(api, PasswordSafeStore(base), scope, ::deviceName, { BrowserUtil.browse(it) }).also { controller ->
            controller.load()
            // Agreeing to send changes ends with the sign-in.
            scope.launch { controller.state.collect { if (it is AuthState.SignedOut) forgetConsent() } }
        }
    }

    /** Codzee replaces a sign-in with the same device name, so the IDE's name is part of it. */
    private fun deviceName(): String {
        val computer = runCatching { InetAddress.getLocalHost().hostName }.getOrNull()?.removeSuffix(".local") ?: "this computer"
        return "${ApplicationNamesInfo.getInstance().fullProductName} on $computer"
    }

    companion object {
        fun getInstance(): CodzeeAccountService = service()
    }
}

internal class PasswordSafeStore(base: String) : TokenStore {
    // Several JetBrains IDEs can share one keychain: the product code keeps their sign-ins apart.
    // A development server gets its own entry, so the real token can never be sent to it.
    private val attributes = CredentialAttributes(
        generateServiceName("Codzee", "Editor token ${ApplicationInfo.getInstance().build.productCode}" + if (base == DEFAULT_API_URL) "" else " $base"),
        "codzee",
    )

    override fun get(): String? = PasswordSafe.instance.getPassword(attributes)?.takeIf { it.isNotEmpty() }

    override fun set(token: String?) = PasswordSafe.instance.set(attributes, token?.let { Credentials("codzee", it) })
}

/** Written into the plugin by the build: the IDE's own ways to ask for it are internal. */
internal fun pluginVersion(): String =
    CodzeeAccountService::class.java.getResource("/codzee-version.txt")?.readText()?.trim() ?: "0"
