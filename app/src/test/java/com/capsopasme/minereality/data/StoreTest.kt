package com.capsopasme.minereality.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class StoreTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun node(id: String) = Node(id = id, name = id, server = "203.0.113.7", port = 443, uuid = "u", sni = "s", publicKey = "k")

    @Test
    fun onlyRemovingNodesCounts() {
        val two = Profile(nodes = listOf(node("a"), node("b")))
        assertTrue(Store.nodeRemoved(two, two.copy(nodes = listOf(node("a")))))
        assertTrue(Store.nodeRemoved(two, Profile()))
        assertFalse(Store.nodeRemoved(two, two.copy(selectedId = "b", settings = Settings(ipv6 = true))))
        assertFalse(Store.nodeRemoved(two, two.copy(nodes = two.nodes + node("c"))))
        // 配置损坏后第一次写入：刚另存的备份不能在同一次操作里被删掉
        assertFalse(Store.nodeRemoved(Profile(), Profile(nodes = listOf(node("a")))))
    }

    @Test
    fun deletesOnlyBackups() {
        val dir = tmp.root
        for (n in listOf("profile.json", "profile.json.bak", "profile.json.1.bad", "profile.json.2.bad", "killswitch")) File(dir, n).writeText("x")
        Store.deleteBackups(dir, keep = File(dir, "profile.json.2.bad"))
        assertEquals(setOf("profile.json", "profile.json.bak", "profile.json.2.bad", "killswitch"), dir.list()!!.toSet())
        Store.deleteBackups(dir)
        assertEquals(setOf("profile.json", "profile.json.bak", "killswitch"), dir.list()!!.toSet())
    }
}
