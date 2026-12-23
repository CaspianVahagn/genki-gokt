package genki.sentinel.store

import gokotlin.sql.*


const val ROLE_MAINTAINER = "maintainer"
const val ROLE_VIEWER = "viewer"

class Member(val repoId: Long, val userId: Long, val username: String, val role: String)

// repo_member: (repo, user) -> role. Rows disappear with the repo or the user (ON DELETE CASCADE).
class MemberRepo(private val store: Store) {
    // Insert or change the role. The caller checks that repo and user exist (the FKs would reject it anyway).
    fun set(repoId: Long, userId: Long, role: String) {
        store.db.exec(
            "INSERT INTO repo_member (repo_id, user_id, role) VALUES (?, ?, ?) ON CONFLICT (repo_id, user_id) DO UPDATE SET role = excluded.role",
            repoId, userId, role,
        )
    }

    fun remove(repoId: Long, userId: Long): Boolean {
        val res = store.db.exec("DELETE FROM repo_member WHERE repo_id = ? AND user_id = ?", repoId, userId)
        return res.rowsAffected() > 0L
    }

    // The role of the user in the repo, or null for a non-member.
    fun roleOf(repoId: Long, userId: Long): String? {
        return store.db.queryValueOrNull<String>("SELECT role FROM repo_member WHERE repo_id = ? AND user_id = ?", repoId, userId)
    }

    // The role of the user in every repo they are a member of, in one query: repo id -> role.
    fun rolesOf(userId: Long): Map<Long, String> {
        val out = mutableMapOf<Long, String>()
        store.db.forEachRow("SELECT repo_id, role FROM repo_member WHERE user_id = ?", userId) {
            var repoId = 0L
            var role = ""
            scan(ptr(repoId), ptr(role))
            out[repoId] = role
        }
        return out
    }

    fun list(repoId: Long): List<Member> {
        return store.db.queryAll(
            "SELECT m.user_id, u.username, m.role FROM repo_member m JOIN user u ON u.id = m.user_id WHERE m.repo_id = ? ORDER BY u.username",
            repoId,
        ) {
            var uid = 0L
            var name = ""
            var role = ""
            scan(ptr(uid), ptr(name), ptr(role))
            Member(repoId, uid, name, role)
        }
    }
}
