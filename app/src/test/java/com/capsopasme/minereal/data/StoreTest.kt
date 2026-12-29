package com.capsopasme.minereal.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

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

    private fun selected(f: File) = (Store.read(f) as Store.Read.Ok).profile.selectedId

    @Test
    fun writeThenRead() {
        val f = File(tmp.root, "profile.json")
        assertEquals(Profile(), (Store.read(f) as Store.Read.Ok).profile) // 还没有文件
        val p = Profile(nodes = listOf(node("a"), node("b")), selectedId = "b", settings = Settings(allowedApps = setOf("x"), killSwitch = true))
        Store.write(f, p)
        assertEquals(p, (Store.read(f) as Store.Read.Ok).profile)
        assertEquals(listOf("profile.json"), tmp.root.list()!!.toList())
    }

    /** VPN 进程读配置时，界面进程可能正写到一半：读的一方不能动那个临时文件（AtomicFile 会把它删掉）。 */
    @Test
    fun readingDoesNotDisturbAWriteInProgress() {
        val f = File(tmp.root, "profile.json")
        Store.write(f, Profile(selectedId = "old"))
        val pending = File(tmp.root, "profile.json.new").apply { writeText("half") }
        assertEquals("old", selected(f))
        assertTrue(pending.exists())
    }

    /** 边写边读：读到的总是完整文件，每次写入都真的生效。 */
    @Test
    fun concurrentReadsNeitherTearNorLoseWrites() {
        val f = File(tmp.root, "profile.json")
        Store.write(f, Profile(nodes = List(20) { node("$it") }, selectedId = "0"))
        val stop = AtomicBoolean(false)
        val bad = AtomicReference<Store.Read?>(null)
        val reader = thread {
            while (!stop.get()) Store.read(f).let { if ((it as? Store.Read.Ok)?.profile?.nodes?.size != 20) bad.set(it) }
        }
        for (i in 1..300) {
            Store.write(f, Profile(nodes = List(20) { node("$it") }, selectedId = "$i"))
            assertEquals("$i", selected(f))
        }
        stop.set(true)
        reader.join()
        assertNull(bad.get())
    }

    /** 替换不了原文件必须抛异常（界面据此提示保存失败），不能悄悄当成功，也不留下临时文件。 */
    @Test
    fun failedWriteIsReported() {
        val target = File(tmp.root, "profile.json").apply { mkdirs(); File(this, "x").writeText("x") }
        assertThrows(IOException::class.java) { Store.write(target, Profile()) }
        assertFalse(File(tmp.root, "profile.json.new").exists())
    }

    /** 重装后要重建 VPN 的只有白名单里的应用；全局模式按整段 UID 覆盖，不需要。 */
    @Test
    fun whitelisted() {
        val s = Settings(allowedApps = setOf("a"))
        assertTrue(s.isWhitelisted("a"))
        assertFalse(s.isWhitelisted("b"))
        assertFalse(s.copy(globalProxy = true).isWhitelisted("a"))
    }

    /**
     * 离开设置页时要不要重载。关掉断网保护又打开、规则还在：不用；
     * 重新打开时规则不在（连接时还没授权 root）：设置没变也必须重载，否则开关开着却没有规则。
     */
    @Test
    fun reloadAfterSettingsPage() {
        val on = Settings(allowedApps = setOf("a"), killSwitch = true)
        val unread = { throw AssertionError("不需要时不该去读标记文件") }
        assertFalse(on.needsReload(on, false, unread))
        assertFalse(on.needsReload(on, true) { true })
        assertTrue(on.needsReload(on, true) { false })
        assertTrue(on.needsReload(on.copy(killSwitch = false), false, unread))
        val off = on.copy(killSwitch = false)
        assertTrue(off.needsReload(on, false, unread))
        assertFalse(off.needsReload(off, true, unread)) // 打开又关掉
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
