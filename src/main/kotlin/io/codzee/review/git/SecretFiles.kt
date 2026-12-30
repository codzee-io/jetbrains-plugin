package io.codzee.review.git

private val SECRET_EXTENSIONS = Regex("""\.(?:pem|key|p12|pfx|jks|keystore|ppk)$""")
private val SECRET_NAMES = setOf(
    "id_rsa", "id_dsa", "id_ecdsa", "id_ed25519", ".envrc",
    ".npmrc", ".pypirc", ".netrc", ".git-credentials", ".htpasswd", "credentials", "credentials.json",
)

/** .env and .env.local, but not the templates teams commit on purpose. */
private val ENV_FILE = Regex("""^\.env(?:\..+)?$""")
private val ENV_TEMPLATE = Regex("""\.(?:example|sample|template|dist|defaults?)$""")

/** Files that usually hold passwords or keys, by name. They are never sent, whether new, changed, tracked or not. */
fun looksLikeSecretFile(path: String): Boolean {
    val name = path.substringAfterLast('/').lowercase()
    if (ENV_FILE.matches(name)) return !ENV_TEMPLATE.containsMatchIn(name)
    return name in SECRET_NAMES || SECRET_EXTENSIONS.containsMatchIn(name)
}
