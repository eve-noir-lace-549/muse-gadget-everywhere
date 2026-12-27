package ai.muse.gadgeteverywhere

import java.io.File
import java.net.URI

/**
 * Pure-JVM parameter validation, workspace path containment, and WebView navigation/resource
 * policy for `screen.live2d`. Uses only standard Java/Kotlin types so unit tests run directly
 * on the JVM without Android stubs.
 */
object Live2dPolicy {
    const val MAX_URL_LENGTH = 4096
    const val MAX_TITLE_LENGTH = 300

    sealed class Target {
        abstract val loadUrl: String
        abstract val title: String
        abstract val sourceKind: String

        data class HttpUrl(
            override val loadUrl: String,
            override val title: String,
            val scheme: String,
            val host: String,
            val effectivePort: Int,
            val exactPath: String,
            val baseDirPath: String,
        ) : Target() {
            override val sourceKind: String = "url"
        }

        data class WorkspaceFile(
            override val loadUrl: String,
            override val title: String,
            val canonicalFile: File,
            val baseDir: File,
            val workspaceRoot: File,
        ) : Target() {
            override val sourceKind: String = "path"
        }
    }

    /**
     * Validates `screen.live2d` parameters and resolves either an HTTP(S) [Target.HttpUrl]
     * or a workspace-contained [Target.WorkspaceFile]. Throws [IllegalArgumentException] on error.
     */
    fun resolveTarget(
        url: String?,
        path: String?,
        title: String = "",
        workspaceRoot: File,
    ): Target {
        require(title.length <= MAX_TITLE_LENGTH) { "title is too long" }
        if (url != null && path != null) throw IllegalArgumentException("specify either url or path, not both")
        if (url == null && path == null) throw IllegalArgumentException("url or path is required")
        return if (url != null) resolveHttpUrl(url, title) else resolveWorkspaceFile(path!!, title, workspaceRoot)
    }

    private fun resolveHttpUrl(url: String, title: String): Target.HttpUrl {
        require(url.isNotEmpty() && url.length <= MAX_URL_LENGTH && !url.contains('\u0000') && url.none { it.isWhitespace() }) {
            "invalid live2d URL"
        }
        val uri = try {
            URI(url)
        } catch (_: Exception) {
            throw IllegalArgumentException("invalid live2d URL")
        }
        val scheme = uri.scheme?.lowercase() ?: ""
        require(scheme == "http" || scheme == "https") { "only HTTP(S) URLs are supported" }
        val host = uri.host?.lowercase()
        require(!host.isNullOrBlank() && uri.rawUserInfo == null) { "invalid live2d URL" }
        require(uri.port == -1 || uri.port in 1..65535) { "invalid live2d URL" }
        val rawPath = uri.rawPath.orEmpty()
        require(!hasEncodedSeparator(rawPath) && !rawPath.contains('\\')) { "invalid live2d URL" }
        val normalizedPath = normalizeHttpPath(uri.path.orEmpty())
        val baseDirPath = computeBaseDirPath(normalizedPath)
        return Target.HttpUrl(
            loadUrl = url,
            title = title,
            scheme = scheme,
            host = host,
            effectivePort = effectivePort(scheme, uri.port),
            exactPath = normalizedPath,
            baseDirPath = baseDirPath,
        )
    }

    private fun resolveWorkspaceFile(path: String, title: String, workspaceRoot: File): Target.WorkspaceFile {
        require(
            path.isNotEmpty() &&
                path.length <= MAX_URL_LENGTH &&
                !path.contains('\u0000') &&
                !path.contains('\\') &&
                !path.contains("://") &&
                !path.startsWith('/'),
        ) { "path must be a relative workspace path" }
        val segments = path.split('/')
        require(segments.none { it.isEmpty() || it == "." || it == ".." || it.startsWith('.') }) {
            "path is outside the workspace or reserved"
        }
        val canonicalRoot = workspaceRoot.canonicalFile
        val canonicalFile = File(canonicalRoot, path).canonicalFile
        require(isInsideDirectory(canonicalFile, canonicalRoot)) { "path is outside the workspace" }
        require(hasNoHiddenSegments(canonicalFile, canonicalRoot)) { "reserved workspace path" }
        require(canonicalFile.isFile) { "workspace file does not exist" }
        val baseDir = canonicalFile.parentFile?.canonicalFile ?: canonicalRoot
        return Target.WorkspaceFile(
            loadUrl = toTripleSlashFileUrl(canonicalFile),
            title = title,
            canonicalFile = canonicalFile,
            baseDir = baseDir,
            workspaceRoot = canonicalRoot,
        )
    }

    /** Returns true only if a top-level WebView navigation to [requestUrl] is permitted for [target]. */
    fun isAllowedNavigation(requestUrl: String?, target: Target): Boolean =
        isAllowedResource(requestUrl = requestUrl, isForMainFrame = true, target = target)

    /**
     * Returns true if WebView may load [requestUrl] for [target].
     * - Main-frame navigations are restricted to the specified target URL/file and its base directory.
     * - Subresources allow relative workspace files (only in WorkspaceFile mode, strictly inside
     *   workspace), HTTPS CDN scripts/assets, same-origin HTTP assets (only when target is HTTP),
     *   and data:/blob: URIs used by WebGL/PixiJS runtimes.
     */
    fun isAllowedResource(requestUrl: String?, isForMainFrame: Boolean, target: Target): Boolean {
        if (requestUrl.isNullOrEmpty() || requestUrl.contains('\u0000')) return false
        if (isForMainFrame) {
            if (requestUrl.length > MAX_URL_LENGTH) return false
            return when (target) {
                is Target.WorkspaceFile -> isAllowedWorkspaceFileUrl(
                    requestUrl = requestUrl,
                    workspaceRoot = target.workspaceRoot,
                    restrictDir = target.baseDir,
                    exactFile = target.canonicalFile,
                )
                is Target.HttpUrl -> isAllowedHttpNavigation(requestUrl, target)
            }
        }
        val lower = requestUrl.lowercase()
        if (lower.startsWith("data:") || lower.startsWith("blob:")) return true
        if (requestUrl.length > MAX_URL_LENGTH) return false
        val uri = try {
            URI(requestUrl)
        } catch (_: Exception) {
            return false
        }
        val scheme = uri.scheme?.lowercase() ?: return false
        return when (scheme) {
            "file" -> target is Target.WorkspaceFile &&
                isAllowedWorkspaceFileUrl(
                    requestUrl = requestUrl,
                    workspaceRoot = target.workspaceRoot,
                    restrictDir = null,
                    exactFile = null,
                )
            "https" -> isValidHttpSubresourceUri(uri)
            "http" -> target is Target.HttpUrl &&
                target.scheme == "http" &&
                isValidHttpSubresourceUri(uri) &&
                uri.host?.lowercase() == target.host &&
                effectivePort("http", uri.port) == target.effectivePort
            else -> false
        }
    }

    private fun isAllowedHttpNavigation(requestUrl: String, target: Target.HttpUrl): Boolean {
        if (requestUrl.any { it.isWhitespace() }) return false
        val uri = try {
            URI(requestUrl)
        } catch (_: Exception) {
            return false
        }
        val scheme = uri.scheme?.lowercase() ?: return false
        if (scheme != target.scheme) return false
        val host = uri.host?.lowercase() ?: return false
        if (host != target.host || uri.rawUserInfo != null) return false
        if (uri.port != -1 && uri.port !in 1..65535) return false
        if (effectivePort(scheme, uri.port) != target.effectivePort) return false
        val rawPath = uri.rawPath.orEmpty()
        if (hasEncodedSeparator(rawPath) || rawPath.contains('\\')) return false
        val normalizedPath = normalizeHttpPath(uri.path.orEmpty())
        return normalizedPath == target.exactPath || normalizedPath.startsWith(target.baseDirPath)
    }

    private fun isValidHttpSubresourceUri(uri: URI): Boolean {
        val host = uri.host
        if (host.isNullOrBlank() || uri.rawUserInfo != null) return false
        return uri.port == -1 || uri.port in 1..65535
    }

    private fun isAllowedWorkspaceFileUrl(
        requestUrl: String,
        workspaceRoot: File,
        restrictDir: File?,
        exactFile: File?,
    ): Boolean {
        val uri = try {
            URI(requestUrl)
        } catch (_: Exception) {
            return false
        }
        if (uri.scheme?.lowercase() != "file") return false
        if (!uri.rawAuthority.isNullOrEmpty()) return false
        val decodedPath = uri.path
        if (decodedPath.isNullOrEmpty() || decodedPath.contains('\u0000') || decodedPath.contains('\\')) return false
        val canonicalRoot = try {
            workspaceRoot.canonicalFile
        } catch (_: Exception) {
            return false
        }
        val canonicalTarget = try {
            File(decodedPath).canonicalFile
        } catch (_: Exception) {
            return false
        }
        if (!isInsideDirectory(canonicalTarget, canonicalRoot)) return false
        if (!hasNoHiddenSegments(canonicalTarget, canonicalRoot)) return false
        if (restrictDir != null) {
            val canonicalBase = try {
                restrictDir.canonicalFile
            } catch (_: Exception) {
                return false
            }
            val matchesExact = exactFile != null && canonicalTarget == exactFile
            val matchesDir = isInsideDirectory(canonicalTarget, canonicalBase)
            if (!matchesExact && !matchesDir) return false
        }
        return true
    }

    private fun isInsideDirectory(file: File, dir: File): Boolean {
        val dirPath = dir.path
        val prefix = if (dirPath.endsWith(File.separator)) dirPath else dirPath + File.separator
        return file.path.startsWith(prefix)
    }

    private fun hasNoHiddenSegments(file: File, root: File): Boolean =
        file.relativeTo(root).invariantSeparatorsPath.split('/').none { it.isEmpty() || it.startsWith('.') }

    private fun hasEncodedSeparator(rawPath: String): Boolean {
        val lower = rawPath.lowercase()
        return "%2f" in lower || "%5c" in lower || "%00" in lower
    }

    private fun effectivePort(scheme: String, port: Int): Int = when {
        port != -1 -> port
        scheme == "https" -> 443
        scheme == "http" -> 80
        else -> -1
    }

    internal fun normalizeHttpPath(path: String): String {
        if (path.isEmpty() || path == "/") return "/"
        val trailingSlash = path.endsWith("/") || path.endsWith("/.") || path.endsWith("/..")
        val stack = ArrayDeque<String>()
        for (segment in path.split('/')) {
            when (segment) {
                "", "." -> Unit
                ".." -> if (stack.isNotEmpty()) stack.removeLast()
                else -> stack.addLast(segment)
            }
        }
        if (stack.isEmpty()) return "/"
        val joined = "/" + stack.joinToString("/")
        return if (trailingSlash) "$joined/" else joined
    }

    internal fun computeBaseDirPath(normalizedPath: String): String {
        if (normalizedPath == "/" || normalizedPath.endsWith("/")) return normalizedPath
        val lastSlash = normalizedPath.lastIndexOf('/')
        val lastSegment = normalizedPath.substring(lastSlash + 1)
        return if ('.' in lastSegment) {
            normalizedPath.substring(0, lastSlash + 1)
        } else {
            "$normalizedPath/"
        }
    }

    internal fun toTripleSlashFileUrl(file: File): String {
        val ascii = file.toURI().toASCIIString()
        return when {
            ascii.startsWith("file:///") -> ascii
            ascii.startsWith("file:/") -> "file:///" + ascii.removePrefix("file:/")
            else -> ascii
        }
    }
}
