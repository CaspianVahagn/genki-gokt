package genki.sentinel.store

import gokotlin.sql.*

// The plugin_kv table (spec 10, 11): one namespace per plugin, the plugin name is part of the primary key. The plugin-facing KvStore
// (genki.sentinel.plugins) binds the plugin name, so a plugin cannot name another's namespace.
class PluginKvRepo(private val store: Store) {
    fun get(plugin: String, key: String): String? {
        return store.db.queryValueOrNull<String>("SELECT value FROM plugin_kv WHERE plugin = ? AND key = ?", plugin, key)
    }

    // Create or replace.
    fun put(plugin: String, key: String, value: String) {
        store.db.exec(
            "INSERT INTO plugin_kv (plugin, key, value) VALUES (?, ?, ?) ON CONFLICT (plugin, key) DO UPDATE SET value = excluded.value",
            plugin, key, value,
        )
    }

    fun delete(plugin: String, key: String): Boolean {
        val res = store.db.exec("DELETE FROM plugin_kv WHERE plugin = ? AND key = ?", plugin, key)
        return res.rowsAffected() > 0L
    }

    // The keys of the plugin that start with prefix ("" = all), sorted.
    fun keys(plugin: String, prefix: String): List<String> {
        return store.db.queryAll("SELECT key FROM plugin_kv WHERE plugin = ? AND (? = '' OR instr(key, ?) = 1) ORDER BY key", plugin, prefix, prefix) {
            var k = ""
            scan(ptr(k))
            k
        }
    }
}
