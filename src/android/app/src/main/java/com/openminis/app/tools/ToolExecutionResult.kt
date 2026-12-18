package com.openminis.app.tools

import com.openminis.app.engine.ToolErrorCode

data class ToolExecutionResult(
    val output: String,
    val success: Boolean,
    val imageData: ByteArray? = null,
    val imageMimeType: String? = null,
    val toolTitle: String = "",
    /** Page URL at time of browser action (for display in preview). */
    val pageURL: String? = null,
    /** Local file path to screenshot JPEG (for thumbnail/detail view). */
    val imageFilePath: String? = null,
    /**
     * iSH-visible linux path the image bytes were persisted to (e.g.
     * `/var/minis/browser/<sid>/screenshot_<ts>.jpg`,
     * `/var/minis/attachments/generated/...`). Used by request-level image
     * budgeting to emit a re-fetchable text placeholder instead of the
     * bytes when the cumulative payload would exceed the per-request cap.
     * Distinct from [imageFilePath] which is a host-OS absolute path that
     * agents cannot directly address.
     */
    val imageLinuxPath: String? = null,
    /**
     * True when the tool did not return within its per-tool-category timeout.
     * Distinct from generic `!success` so the UI can render a TIMEOUT status
     * (clock icon) instead of a FAILED status (error icon). Mirrors a failure
     * subclassification iOS handles inline via error-message parsing.
     */
    val timedOut: Boolean = false,
    /** [P-27] Stable structured error code; null on success. */
    val errorCode: ToolErrorCode? = null,
    /** [P-27] Linux-visible path of the full result when the output was capped. */
    val artifactPath: String? = null,
    /** [P-27] True when [output] is a bounded preview of a larger result. */
    val truncated: Boolean = false,
    /** [P-27] Length of the complete result before capping. */
    val originalChars: Int = output.length,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is ToolExecutionResult) return false
        return coreEquals(other) && mediaEquals(other) && metaEquals(other)
    }

    private fun coreEquals(other: ToolExecutionResult): Boolean =
        output == other.output && success == other.success && toolTitle == other.toolTitle &&
            timedOut == other.timedOut && errorCode == other.errorCode

    private fun mediaEquals(other: ToolExecutionResult): Boolean =
        imageData.contentEquals(other.imageData) && imageMimeType == other.imageMimeType &&
            pageURL == other.pageURL && imageFilePath == other.imageFilePath &&
            imageLinuxPath == other.imageLinuxPath

    private fun metaEquals(other: ToolExecutionResult): Boolean =
        artifactPath == other.artifactPath && truncated == other.truncated &&
            originalChars == other.originalChars

    override fun hashCode(): Int {
        var result = output.hashCode()
        result = 31 * result + success.hashCode()
        result = 31 * result + (imageData?.contentHashCode() ?: 0)
        result = 31 * result + (imageMimeType?.hashCode() ?: 0)
        result = 31 * result + toolTitle.hashCode()
        result = 31 * result + (pageURL?.hashCode() ?: 0)
        result = 31 * result + (imageFilePath?.hashCode() ?: 0)
        result = 31 * result + (imageLinuxPath?.hashCode() ?: 0)
        result = 31 * result + timedOut.hashCode()
        result = 31 * result + (errorCode?.hashCode() ?: 0)
        result = 31 * result + (artifactPath?.hashCode() ?: 0)
        result = 31 * result + truncated.hashCode()
        result = 31 * result + originalChars
        return result
    }
}
