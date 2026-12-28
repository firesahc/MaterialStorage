package me.gm.cleaner.client.ui.storageredirect

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import java.io.File

/** 静态边界检查。保存、重挂和列表绑定都不能成为权限写入入口。 */
class EditorPermissionBoundaryTest {
    private val editor = File("src/main/java/me/gm/cleaner/client/ui/storageredirect")
    private val write = Regex("""\.\s*setPackagePermission\s*\(""")

    @Test fun onlyPermissionMenuAndItsBinderDelegateMayWritePermissions() {
        val calls = editor.walkTopDown().filter { it.extension == "kt" }.flatMap { file ->
            write.findAll(file.readText()).map { file.name }
        }.sorted().toList()
        assertEquals(listOf("PermissionsCategoryAdapter.kt", "StorageRedirectViewModel.kt"), calls)

        val adapter = editor.resolve("PermissionsCategoryAdapter.kt").readText()
        val menu = adapter.substringAfter("popupWindow.onItemClickListener =", "")
            .substringBefore("binding.root.setOnClickListener")
        assertEquals(1, write.findAll(menu).count())
    }

    @Test fun bindingDoesNotQueuePermissionChangesForLaterSave() {
        for (file in editor.walkTopDown().filter { it.extension == "kt" }) {
            assertFalse(file.name, "permissionToGrant" in file.readText())
        }
    }
}
