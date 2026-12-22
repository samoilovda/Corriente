package com.corriente.app.sync

import com.corriente.data.sync.SyncFolderUnavailableException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

/** Ревизия 22.12, №10: недоступная папка — ошибка, а не пустой список. */
class DocumentTreeTest {

    private val nodes = mapOf(
        "root" to listOf(TreeNode("c", "changes", true), TreeNode("f", "desktop.ini", false)),
        "c" to listOf(TreeNode("d", "device", true)),
        "d" to listOf(TreeNode("1", "0000000001.json", false)),
    )

    @Test
    fun `содержимое папки, отсутствующая папка и файл`() {
        val tree = DocumentTree("root") { nodes.getValue(it) }
        assertEquals(listOf("changes", "desktop.ini"), tree.list(""))
        assertEquals(listOf("0000000001.json"), tree.list("changes/device"))
        assertEquals(emptyList<String>(), tree.list("snapshots"))
        assertEquals(emptyList<String>(), tree.list("changes/device/0000000001.json"))
        assertEquals(emptyList<String>(), tree.list("desktop.ini"))
    }

    @Test
    fun `отозванный доступ и молчащий провайдер — папка недоступна`() {
        assertThrows(SyncFolderUnavailableException::class.java) { DocumentTree("root") { throw SecurityException("no grant") }.list("changes") }
        assertThrows(SyncFolderUnavailableException::class.java) { DocumentTree("root") { null }.list("") }
    }
}
