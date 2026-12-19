package com.henry.dalapp.session

/** Android owns notification permission and delivery. A task must not depend on the display of an alert. */
interface TaskAlerts {
    fun localCompleted(sessionId: String, runId: String)
    fun localFailed(sessionId: String, runId: String)
    fun localApprovalRequested(sessionId: String, requestId: String)
    fun localApprovalResolved(sessionId: String, requestId: String)
}
