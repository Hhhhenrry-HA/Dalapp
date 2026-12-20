package com.henry.dalapp.feature.chat

import com.henry.dalapp.agent.AgentMessage
import com.henry.dalapp.agent.MessageRole
import com.henry.dalapp.agent.ToolCall
import com.henry.dalapp.agent.ToolOutcomeStatus
import com.henry.dalapp.env.ToolNames
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FileToolPresentationTest {
    private fun args(json: String) = requireNotNull(json.toolJson())

    @Test fun memoryRoutingUsesExplicitScopeOnTheCallOrReceipt() {
        val memory = args("""{"scope":"memory","path":"user.md"}""")
        val workspace = args("""{"scope":"workspace","path":"memory/user.md"}""")
        val receipt = args("""{"ok":true,"scope":"memory","path":"user.md"}""")
        val shared = args("""{"scope":"shared","path":"user.md"}""")
        assertEquals("shared", memoryScope(ToolNames.WRITE, shared))
        assertEquals("shared", memoryScope(ToolNames.READ, null, shared))
        assertNull(workspaceToolTarget(ToolNames.WRITE, shared, null))
        assertEquals("memory", memoryScope(ToolNames.WRITE, memory))
        assertNull(memoryScope(ToolNames.WRITE, null))
        assertEquals("memory", memoryScope(ToolNames.READ, null, receipt))
        assertNull(memoryScope(ToolNames.WRITE, workspace))
        assertNull(memoryScope(ToolNames.SHELL, memory))
        assertNull(memoryScope(ToolNames.READ, args("""{"path":"memory/user.md"}""")))
    }

    @Test fun workspacePresentationUsesTheRecordedTargetForEveryOutcome() {
        val request = args("""{"path":"report.txt","workspace":"server-a"}""")
        val actual = WorkspaceToolTarget("server-b", "服务器 · sam@b:/data")
        for (name in listOf(ToolNames.WRITE, ToolNames.SHELL)) {
            for (outcome in listOf("\"ok\":true", "\"ok\":false", "\"ok\":false,\"approved\":false")) {
                val snapshot = args("""{"workspace":"server-b","workspaceName":"服务器 · sam@b:/data",$outcome}""")
                assertEquals(actual, workspaceToolTarget(name, request, snapshot))
                assertEquals(actual, workspaceToolTarget(name, null, snapshot))
            }
        }
        val prepared = args("""{"workspace":"local","workspaceName":"手机工作区"}""")
        assertEquals(WorkspaceToolTarget("local", "手机工作区"), workspaceToolTarget(ToolNames.WRITE, request, prepared))
        assertEquals(WorkspaceToolTarget("server-a", null), workspaceToolTarget(ToolNames.WRITE, request, null))
        assertNull(workspaceToolTarget(ToolNames.WRITE, args("""{"path":"report.txt"}"""), null))
        assertNull(workspaceToolTarget(ToolNames.WRITE, args("""{"scope":"memory","path":"user.md"}"""), null))
        assertNull(workspaceToolTarget(ToolNames.WRITE, null, args("""{"scope":"memory","path":"user.md"}""")))
    }

    @Test fun approvalReportsDestructiveEffectsBeforeExecutionWithoutClaimingAnActualOverwrite() {
        val write = fileApprovalPreview(ToolNames.WRITE, args("""{"path":"user.md","content":""}"""))!!
        assertTrue(write.mayOverwrite)
        val create = fileApprovalPreview(ToolNames.WRITE, args("""{"path":"user.md","content":""}"""),
            args("""{"created":true,"overwritten":false}"""))!!
        assertFalse(create.mayOverwrite)
        assertEquals(FileEffect.CREATE, create.changes.single().effect)
        assertTrue(fileApprovalPreview(ToolNames.WRITE, args("""{"path":"user.md","content":""}"""),
            args("""{"created":false,"overwritten":true}"""))!!.mayOverwrite)
        assertEquals(listOf(FileChange(FileEffect.WRITE, "user.md")), write.changes)
        val move = fileApprovalPreview(ToolNames.MOVE, args("""{"fromPath":"old","toPath":"new","overwrite":true}"""))!!
        assertTrue(move.mayOverwrite)
        assertEquals(listOf(FileChange(FileEffect.MOVE, "old", "new")), move.changes)
        assertFalse(fileApprovalPreview(ToolNames.MOVE, args("""{"fromPath":"old","toPath":"new"}"""))!!.mayOverwrite)
        val delete = fileApprovalPreview(ToolNames.DELETE, args("""{"path":"old"}"""))!!
        assertEquals(listOf(FileChange(FileEffect.DELETE, "old")), delete.changes)
        val patch = fileApprovalPreview(ToolNames.APPLY_PATCH, args("""{
            "scope":"memory", "files":[{"path":"plans.md","delete":true},
            {"path":"plans/current.md","content":""},
            {"path":"notes.md","moveTo":"plans/notes.md","edits":[{"oldString":"old","newString":"new"}]}]
        }"""))!!
        assertFalse(patch.mayOverwrite)
        assertEquals(listOf(
            FileChange(FileEffect.DELETE, "plans.md"),
            FileChange(FileEffect.CREATE, "plans/current.md"),
            FileChange(FileEffect.MOVE, "notes.md", "plans/notes.md"),
            FileChange(FileEffect.UPDATE, "plans/notes.md"),
        ), patch.changes)
    }

    @Test fun preparedPatchShowsOnlyTheChangesThatWillBePublished() {
        val request = args("""{"files":[{"path":"a","edits":[{"oldString":"x","newString":"x"}]},{"path":"b","moveTo":"c"}]}""")
        val planned = args("""{"changes":[{"action":"move","path":"c","fromPath":"b","toPath":"c"}]}""")
        assertEquals(2, fileApprovalPreview(ToolNames.APPLY_PATCH, request)!!.changes.size)
        assertEquals(listOf(FileChange(FileEffect.MOVE, "b", "c")),
            fileApprovalPreview(ToolNames.APPLY_PATCH, request, planned)!!.changes)
        val targetOnly = args("""{"workspace":"local","workspaceName":"手机工作区"}""")
        assertEquals(fileApprovalPreview(ToolNames.APPLY_PATCH, request), fileApprovalPreview(ToolNames.APPLY_PATCH, request, targetOnly))
        val move = args("""{"fromPath":"./b","toPath":"./c"}""")
        val normalized = args("""{"workspace":"server-b","workspaceName":"服务器 · sam@b:/data","fromPath":"b","toPath":"c"}""")
        assertEquals(listOf(FileChange(FileEffect.MOVE, "b", "c")), fileApprovalPreview(ToolNames.MOVE, move, normalized)!!.changes)
    }

    @Test fun timelineDoesNotExposeNewMutationPathsSearchTermsOrLocalMemoryNames() {
        val cases = mapOf(
            ToolNames.APPLY_PATCH to """{"files":[{"path":"private/secret.txt","delete":true}]}""",
            ToolNames.DELETE to """{"path":"private/secret.txt"}""",
            ToolNames.MOVE to """{"fromPath":"private/secret.txt","toPath":"private/new"}""",
            ToolNames.GREP to """{"path":"private/secret.txt","pattern":"password"}""",
            ToolNames.GLOB to """{"path":"private/secret.txt","pattern":"*"}""",
            ToolNames.LS to """{"path":"private/secret.txt"}""",
            ToolNames.READ_IMAGE to """{"path":"private/secret.png"}""",
            ToolNames.READ to """{"scope":"memory","path":"private/secret.txt"}""",
            ToolNames.SHELL to """{"command":"echo secret"}""",
        )
        for ((name, json) in cases) {
            val call = ToolCall("id", name, json)
            val batch = AgentMessage(role = MessageRole.ASSISTANT, toolCalls = listOf(call))
            assertNull(ToolStep(batch, call, null, ToolOutcomeStatus.AWAITING_APPROVAL).target())
        }
    }

    @Test fun receiptsDistinguishIncompleteSearchPaginationNoChangesAndUnconfirmedRollback() {
        fun notices(name: String, json: String) = fileReceiptNotices(name, args(json)).toSet()
        assertEquals(setOf(FileReceiptNotice.MORE_RESULTS, FileReceiptNotice.SEARCH_INCOMPLETE, FileReceiptNotice.FILES_SKIPPED),
            notices(ToolNames.GREP, """{"ok":true,"searchComplete":false,"truncated":true,"skippedFiles":2,"items":[]}"""))
        assertEquals(setOf(FileReceiptNotice.MORE_RESULTS),
            notices(ToolNames.GLOB, """{"ok":true,"searchComplete":true,"truncated":true,"skippedFiles":0}"""))
        assertEquals(setOf(FileReceiptNotice.READ_PARTIAL), notices(ToolNames.READ,
            """{"ok":true,"type":"file","truncated":true,"nextOffset":8,"nextColumn":20}"""))
        assertEquals(setOf(FileReceiptNotice.PATCH_UNCHANGED), notices(ToolNames.APPLY_PATCH,
            """{"ok":true,"phase":"unchanged","filesChanged":0,"changes":[]}"""))
        assertEquals(setOf(FileReceiptNotice.MOVE_UNCHANGED), notices(ToolNames.MOVE,
            """{"ok":true,"mode":"directory","movedCount":0,"noOp":true}"""))
        assertEquals(emptySet<FileReceiptNotice>(), notices(ToolNames.MOVE,
            """{"ok":true,"mode":"directory","movedCount":0,"noOp":false}"""))
        assertEquals(setOf(FileReceiptNotice.ROLLBACK_UNCONFIRMED), notices(ToolNames.APPLY_PATCH,
            """{"ok":false,"phase":"failed","error":"rollback_unconfirmed","recoveryPath":".dalapp-txn-1"}"""))
    }
}
