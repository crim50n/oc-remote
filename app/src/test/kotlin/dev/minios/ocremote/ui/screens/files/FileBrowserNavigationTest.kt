package dev.minios.ocremote.ui.screens.files

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FileBrowserNavigationTest {
    @Test fun nestedDirectoryIncludesOnlyWorkspaceRelativeAncestors() {
        val root = "/private/server/accounts/my project"
        assertEquals("main code", workspaceFolderName(root, "src/main code"))
        assertEquals(
            listOf(
                WorkspaceFolderBreadcrumb("", "my project"),
                WorkspaceFolderBreadcrumb("src", "src"),
                WorkspaceFolderBreadcrumb("src/main code", "main code"),
            ),
            workspaceFolderBreadcrumbs(root, "$root/src/./tests/../main code/"),
        )
    }

    @Test fun windowsDirectoriesUseTheSameRelativeTargetsAndPreserveTheirDisplayCase() {
        val root = "D:\\Work\\Project\\"
        assertEquals("UI", workspaceFolderName(root, "d:\\work\\project\\src\\UI\\"))
        assertEquals(
            listOf(
                WorkspaceFolderBreadcrumb("", "Project"),
                WorkspaceFolderBreadcrumb("src", "src"),
                WorkspaceFolderBreadcrumb("src/UI", "UI"),
            ),
            workspaceFolderBreadcrumbs(root, "d:\\work\\project\\src\\UI\\"),
        )
    }

    @Test fun unlistedOrExternalFoldersDoNotProduceWorkspaceBreadcrumbs() {
        assertTrue(workspaceFolderBreadcrumbs("/work/project", null).isEmpty())
        assertTrue(workspaceFolderBreadcrumbs("/work/project", "/work/project-other/private").isEmpty())
        assertTrue(workspaceFolderBreadcrumbs("/work/project", "src/../../private").isEmpty())
        assertEquals("private", workspaceFolderName("/work/project", "/work/project-other/private"))
        assertEquals(listOf(WorkspaceFolderBreadcrumb("", null)), workspaceFolderBreadcrumbs("/", ""))
    }

    @Test fun upStopsAtEachEstablishedBrowsingBoundary() {
        assertNull(workspaceDirectoryParent("", "/work/project", "/work/project"))
        assertEquals("", workspaceDirectoryParent("src", "/work/project", "/work/project"))
        assertEquals(
            "/external/folder",
            workspaceDirectoryParent("/external/folder/child", "/work/project", "/external/folder"),
        )
        assertNull(workspaceDirectoryParent("/external/folder", "/work/project", "/external/folder"))
    }
}
