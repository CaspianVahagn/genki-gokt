package genki.sentinel.plugins

import genki.dsl.writeErr
import genki.sentinel.store.AuditRepo
import genki.sentinel.store.PluginKvRepo
import genki.sentinel.store.SecretRepo
import genki.sentinel.vault.Vault

// What a plugin gets in init(ctx). Spec: docs/spec/10-plugins.md.
class PluginContext(
    val name: String,
    // Namespaced to this plugin (table plugin_kv).
    val store: KvStore,
    // Global secrets by name, audited as plugin:<name>.
    val vault: VaultReader,
    // The server log with the prefix "plugin <name>:".
    val log: Logger,
    // install(plugin, config = ...) overlaid by the environment variables GENKI_PLUGIN_<NAME>_<KEY> (the environment wins).
    val config: Map<String, String>,
)

interface Logger {
    fun info(message: String)

    fun warn(message: String)

    fun error(message: String)
}

// The prefix is "plugin <name>:" and goes to stderr like the Sentinel's other log lines (sink: tests capture it).
class PluginLogger(private val plugin: String, private val sink: (String) -> Unit = { s -> writeErr(s) }) : Logger {
    override fun info(message: String) = sink("genki sentinel: plugin " + plugin + ": " + message + "\n")

    override fun warn(message: String) = sink("genki sentinel: plugin " + plugin + ": warning: " + message + "\n")

    override fun error(message: String) = sink("genki sentinel: plugin " + plugin + ": error: " + message + "\n")
}

const val MAX_KV_KEY = 512
const val MAX_KV_VALUE = 1 shl 20

// Key/value storage of one plugin. A value is text (JSON for structured data). keys(prefix) is sorted.
interface KvStore {
    fun get(key: String): String?

    fun put(key: String, value: String)

    fun delete(key: String): Boolean

    fun keys(prefix: String = ""): List<String>
}

// KvStore over plugin_kv with the plugin name bound: no method names another plugin's namespace.
class PluginKv(private val plugin: String, private val repo: PluginKvRepo) : KvStore {
    override fun get(key: String): String? = repo.get(plugin, key)

    override fun put(key: String, value: String) {
        if (key == "" || key.length > MAX_KV_KEY) throw IllegalArgumentException("kv key must be 1.." + MAX_KV_KEY.toString() + " bytes")
        if (value.length > MAX_KV_VALUE) throw IllegalArgumentException("kv value is larger than " + MAX_KV_VALUE.toString() + " bytes")
        repo.put(plugin, key, value)
    }

    override fun delete(key: String): Boolean = repo.delete(plugin, key)

    override fun keys(prefix: String): List<String> = repo.keys(plugin, prefix)
}

// Secrets for plugins: global ones only (a repo-scoped secret and a missing one both read null). Every call is audited as
// actor plugin:<name>, action secret.get, outcome granted | denied | error; the value is never logged.
interface VaultReader {
    fun secret(name: String): String?
}

private const val MAX_NAME_IN_AUDIT = 256

class AuditedVaultReader(
    private val plugin: String,
    private val secrets: SecretRepo,
    private val vault: Vault,
    private val audit: AuditRepo,
    private val log: Logger,
) : VaultReader {
    override fun secret(name: String): String? {
        val actor = "plugin:" + plugin
        val shown = if (name.length > MAX_NAME_IN_AUDIT) name.substring(0, MAX_NAME_IN_AUDIT) else name
        val meta = secrets.get(name, null)
        if (meta == null) {
            audit.append(actor, "secret.get", null, shown, null, "denied")
            log.warn("secret " + shown + " denied (no such global secret)")
            return null
        }
        val value: String
        try {
            value = vault.reveal(meta.id)
        } catch (e: Exception) {
            audit.append(actor, "secret.get", meta.id, meta.name, null, "error")
            log.error("secret " + meta.name + " is unavailable")
            return null
        }
        audit.append(actor, "secret.get", meta.id, meta.name, null, "granted")
        return value
    }
}
