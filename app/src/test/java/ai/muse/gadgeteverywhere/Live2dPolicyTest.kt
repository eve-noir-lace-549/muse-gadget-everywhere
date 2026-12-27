package ai.muse.gadgeteverywhere

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File
import java.nio.file.Files

/** Pure JVM unit tests for [Live2dPolicy] parameter validation, workspace containment, and WebView navigation/resource filtering. */
class Live2dPolicyTest {

    private fun withWorkspace(block: (parent: File, workspace: File) -> Unit) {
        val parent = Files.createTempDirectory("live2d-policy-test").toFile()
        val workspace = File(parent, "workspace").apply { mkdirs() }
        try {
            block(parent, workspace)
        } finally {
            parent.deleteRecursively()
        }
    }

    private fun assertRejects(message: String = "expected IllegalArgumentException", block: () -> Unit) {
        try {
            block()
            fail(message)
        } catch (_: IllegalArgumentException) {
            // expected
        }
    }

    @Test
    fun requiresExactlyOneOfUrlOrPathAndBoundsTitle() = withWorkspace { _, ws ->
        val index = File(ws, "live2d/index.html").apply { parentFile!!.mkdirs(); writeText("<html/>") }
        assertTrue(index.isFile)

        // Neither url nor path
        assertRejects { Live2dPolicy.resolveTarget(url = null, path = null, workspaceRoot = ws) }
        // Both url and path
        assertRejects {
            Live2dPolicy.resolveTarget(
                url = "https://example.com/live2d/index.html",
                path = "live2d/index.html",
                workspaceRoot = ws,
            )
        }
        // Title length boundary
        val maxTitle = "a".repeat(Live2dPolicy.MAX_TITLE_LENGTH)
        val ok = Live2dPolicy.resolveTarget(url = null, path = "live2d/index.html", title = maxTitle, workspaceRoot = ws)
        assertEquals(maxTitle, ok.title)
        assertRejects {
            Live2dPolicy.resolveTarget(
                url = null,
                path = "live2d/index.html",
                title = "a".repeat(Live2dPolicy.MAX_TITLE_LENGTH + 1),
                workspaceRoot = ws,
            )
        }
    }

    @Test
    fun validatesHttpAndHttpsUrlsAndRejectsUnsafeSchemesOrCredentials() = withWorkspace { _, ws ->
        val https = Live2dPolicy.resolveTarget(
            url = "https://Example.COM/live2d/index.html?model=eve#idle",
            path = null,
            title = "Eve",
            workspaceRoot = ws,
        ) as Live2dPolicy.Target.HttpUrl
        assertEquals("url", https.sourceKind)
        assertEquals("https", https.scheme)
        assertEquals("example.com", https.host)
        assertEquals(443, https.effectivePort)
        assertEquals("/live2d/index.html", https.exactPath)
        assertEquals("/live2d/", https.baseDirPath)

        val localHttp = Live2dPolicy.resolveTarget(
            url = "http://127.0.0.1:8080/live2d",
            path = null,
            workspaceRoot = ws,
        ) as Live2dPolicy.Target.HttpUrl
        assertEquals("http", localHttp.scheme)
        assertEquals("127.0.0.1", localHttp.host)
        assertEquals(8080, localHttp.effectivePort)
        assertEquals("/live2d", localHttp.exactPath)
        assertEquals("/live2d/", localHttp.baseDirPath)

        for (bad in listOf(
            "",
            "   ",
            "file:///etc/passwd",
            "javascript:alert(1)",
            "data:text/html,<script>alert(1)</script>",
            "content://ai.muse.gadgeteverywhere/secret",
            "intent://scan/#Intent;end",
            "ftp://example.com/live2d/index.html",
            "https://user:pass@example.com/live2d/index.html",
            "https://user@example.com/live2d/index.html",
            "https:///live2d/index.html",
            "http://example.com:0/index.html",
            "https://example.com/live2d/..%2fadmin",
            "https://example.com/live2d/a b.html",
            "https://example.com/live2d/index.html\nX-Injected: 1",
            "https://example.com/" + "a".repeat(Live2dPolicy.MAX_URL_LENGTH),
        )) {
            assertRejects("should reject url: $bad") {
                Live2dPolicy.resolveTarget(url = bad, path = null, workspaceRoot = ws)
            }
        }
    }

    @Test
    fun resolvesWorkspaceRelativePathsAndBlocksEscapeAndSymlinks() = withWorkspace { parent, ws ->
        val viewer = File(ws, "live2d/index.html").apply { parentFile!!.mkdirs(); writeText("<html/>") }
        val rootViewer = File(ws, "index.html").apply { writeText("<html/>") }
        val hiddenFile = File(ws, ".hidden/index.html").apply { parentFile!!.mkdirs(); writeText("<html/>") }
        val hiddenChild = File(ws, "live2d/.secret.html").apply { writeText("<html/>") }
        val outsideFile = File(parent, "secret.html").apply { writeText("secret") }
        val siblingPrefixDir = File(parent, "workspace-evil").apply { mkdirs() }
        val siblingPrefixFile = File(siblingPrefixDir, "index.html").apply { writeText("evil") }
        assertTrue(hiddenFile.isFile && hiddenChild.isFile && outsideFile.isFile && siblingPrefixFile.isFile)

        // Symlink inside workspace pointing outside workspace
        val escapeLink = File(ws, "live2d/escape.html")
        Files.createSymbolicLink(escapeLink.toPath(), outsideFile.toPath())

        // Symlink directory pointing to sibling with matching name prefix ("workspace-evil")
        val prefixLinkDir = File(ws, "evil-dir")
        Files.createSymbolicLink(prefixLinkDir.toPath(), siblingPrefixDir.toPath())

        // Valid relative paths
        val resolved = Live2dPolicy.resolveTarget(url = null, path = "live2d/index.html", workspaceRoot = ws) as Live2dPolicy.Target.WorkspaceFile
        assertEquals("path", resolved.sourceKind)
        assertEquals(viewer.canonicalFile, resolved.canonicalFile)
        assertEquals(viewer.parentFile!!.canonicalFile, resolved.baseDir)
        assertTrue(resolved.loadUrl.startsWith("file:///"))
        assertTrue(resolved.loadUrl.endsWith("/workspace/live2d/index.html"))

        val resolvedRoot = Live2dPolicy.resolveTarget(url = null, path = "index.html", workspaceRoot = ws) as Live2dPolicy.Target.WorkspaceFile
        assertEquals(rootViewer.canonicalFile, resolvedRoot.canonicalFile)
        assertEquals(ws.canonicalFile, resolvedRoot.baseDir)

        for (badPath in listOf(
            "",
            "   ",
            "../secret.html",
            "live2d/../../secret.html",
            "../workspace-evil/index.html",
            "/etc/passwd",
            viewer.absolutePath,
            "file://${viewer.absolutePath}",
            "live2d\\index.html",
            "live2d/./index.html",
            "live2d//index.html",
            ".hidden/index.html",
            "live2d/.secret.html",
            "live2d/missing.html",
            "live2d", // directory, not a file
            "live2d/escape.html", // symlink escape
            "evil-dir/index.html", // symlink to sibling prefix dir
            "live2d/index.html\u0000.txt",
        )) {
            assertRejects("should reject path: $badPath") {
                Live2dPolicy.resolveTarget(url = null, path = badPath, workspaceRoot = ws)
            }
        }
    }

    @Test
    fun restrictsWorkspaceNavigationAndAllowsRelativeAndHttpsCdnSubresources() = withWorkspace { parent, ws ->
        val viewer = File(ws, "live2d/index.html").apply { parentFile!!.mkdirs(); writeText("<html/>") }
        val subPage = File(ws, "live2d/sub.html").apply { writeText("<html/>") }
        val modelJson = File(ws, "live2d/model/eve.model3.json").apply { parentFile!!.mkdirs(); writeText("{}") }
        val sharedModel = File(ws, "models/eve.moc3").apply { parentFile!!.mkdirs(); writeText("moc") }
        val otherWorkspacePage = File(ws, "other/page.html").apply { parentFile!!.mkdirs(); writeText("<html/>") }
        val hiddenWorkspace = File(ws, "live2d/.env").apply { writeText("SECRET=1") }
        val outside = File(parent, "musegadget/pairing.json").apply { parentFile!!.mkdirs(); writeText("{}") }
        val symlinkOut = File(ws, "live2d/model/leak.json")
        Files.createSymbolicLink(symlinkOut.toPath(), outside.toPath())

        val target = Live2dPolicy.resolveTarget(url = null, path = "live2d/index.html", workspaceRoot = ws)
        val viewerUrl = Live2dPolicy.toTripleSlashFileUrl(viewer)
        val subPageUrl = Live2dPolicy.toTripleSlashFileUrl(subPage)
        val modelUrl = Live2dPolicy.toTripleSlashFileUrl(modelJson)
        val sharedModelUrl = Live2dPolicy.toTripleSlashFileUrl(sharedModel)
        val otherPageUrl = Live2dPolicy.toTripleSlashFileUrl(otherWorkspacePage)
        val hiddenUrl = Live2dPolicy.toTripleSlashFileUrl(hiddenWorkspace)
        val outsideUrl = Live2dPolicy.toTripleSlashFileUrl(outside)
        val symlinkOutUrl = Live2dPolicy.toTripleSlashFileUrl(symlinkOut)

        // Main-frame navigation: allowed only for specified file & its base directory
        assertTrue(Live2dPolicy.isAllowedNavigation(viewerUrl, target))
        assertTrue(Live2dPolicy.isAllowedNavigation("$viewerUrl?v=2#idle", target))
        assertTrue(Live2dPolicy.isAllowedNavigation(subPageUrl, target))

        // Main-frame navigation: blocked for arbitrary sites, other workspace dirs, outside files, special schemes
        assertFalse(Live2dPolicy.isAllowedNavigation("https://example.com/", target))
        assertFalse(Live2dPolicy.isAllowedNavigation("https://cdn.jsdelivr.net/npm/pixi.js", target))
        assertFalse(Live2dPolicy.isAllowedNavigation(otherPageUrl, target))
        assertFalse(Live2dPolicy.isAllowedNavigation(outsideUrl, target))
        assertFalse(Live2dPolicy.isAllowedNavigation(symlinkOutUrl, target))
        assertFalse(Live2dPolicy.isAllowedNavigation(hiddenUrl, target))
        assertFalse(Live2dPolicy.isAllowedNavigation("$viewerUrl/../../../musegadget/pairing.json", target))
        assertFalse(Live2dPolicy.isAllowedNavigation("file://${ws.canonicalPath}/live2d/../../musegadget/pairing.json", target))
        assertFalse(Live2dPolicy.isAllowedNavigation("file://${ws.canonicalPath}/live2d/%2e%2e/%2e%2e/musegadget/pairing.json", target))
        assertFalse(Live2dPolicy.isAllowedNavigation("file://attacker.example/etc/passwd", target))
        assertFalse(Live2dPolicy.isAllowedNavigation("javascript:alert(1)", target))
        assertFalse(Live2dPolicy.isAllowedNavigation("data:text/html,hi", target))
        assertFalse(Live2dPolicy.isAllowedNavigation("intent://foo", target))

        // Subresources: allow workspace files (including cache-busting query), HTTPS CDN scripts, data:/blob:
        assertTrue(Live2dPolicy.isAllowedResource(modelUrl, isForMainFrame = false, target = target))
        assertTrue(Live2dPolicy.isAllowedResource("$modelUrl?t=12345", isForMainFrame = false, target = target))
        assertTrue(Live2dPolicy.isAllowedResource(sharedModelUrl, isForMainFrame = false, target = target))
        assertTrue(
            Live2dPolicy.isAllowedResource(
                "https://cdn.jsdelivr.net/npm/pixi.js@6.5.10/dist/browser/pixi.min.js",
                isForMainFrame = false,
                target = target,
            ),
        )
        assertTrue(
            Live2dPolicy.isAllowedResource(
                "https://cubism.live2d.com/sdk-web/cubismcore/live2dcubismcore.min.js",
                isForMainFrame = false,
                target = target,
            ),
        )
        assertTrue(
            Live2dPolicy.isAllowedResource(
                "https://cdn.jsdelivr.net/npm/pixi-live2d-display@0.4.0/dist/cubism4.min.js",
                isForMainFrame = false,
                target = target,
            ),
        )
        assertTrue(Live2dPolicy.isAllowedResource("blob:null/1234-5678", isForMainFrame = false, target = target))
        assertTrue(Live2dPolicy.isAllowedResource("data:image/png;base64," + "A".repeat(5000), isForMainFrame = false, target = target))

        // Subresources: block outside workspace, traversal, symlinks out, dotfiles, cleartext http, credentials, content://
        assertFalse(Live2dPolicy.isAllowedResource(outsideUrl, isForMainFrame = false, target = target))
        assertFalse(Live2dPolicy.isAllowedResource("file://${ws.canonicalPath}/live2d/../../musegadget/pairing.json", isForMainFrame = false, target = target))
        assertFalse(Live2dPolicy.isAllowedResource("file://${ws.canonicalPath}/live2d/%2e%2e/%2e%2e/musegadget/pairing.json", isForMainFrame = false, target = target))
        assertFalse(Live2dPolicy.isAllowedResource(symlinkOutUrl, isForMainFrame = false, target = target))
        assertFalse(Live2dPolicy.isAllowedResource(hiddenUrl, isForMainFrame = false, target = target))
        assertFalse(Live2dPolicy.isAllowedResource("http://cdn.jsdelivr.net/npm/pixi.js", isForMainFrame = false, target = target))
        assertFalse(Live2dPolicy.isAllowedResource("https://user:pass@cdn.jsdelivr.net/a.js", isForMainFrame = false, target = target))
        assertFalse(Live2dPolicy.isAllowedResource("content://ai.muse.gadgeteverywhere/files", isForMainFrame = false, target = target))
        assertFalse(Live2dPolicy.isAllowedResource("file://evil.example/workspace/live2d/index.html", isForMainFrame = false, target = target))
    }

    @Test
    fun restrictsHttpAndHttpsTargetsToSameOriginAndDirectoryAndNeverAllowsFileAccess() = withWorkspace { _, ws ->
        val localFile = File(ws, "live2d/index.html").apply { parentFile!!.mkdirs(); writeText("<html/>") }
        val localFileUrl = Live2dPolicy.toTripleSlashFileUrl(localFile)

        // HTTPS target
        val httpsTarget = Live2dPolicy.resolveTarget(
            url = "https://viewer.example.com/live2d/index.html",
            path = null,
            workspaceRoot = ws,
        )
        assertTrue(Live2dPolicy.isAllowedNavigation("https://viewer.example.com/live2d/index.html", httpsTarget))
        assertTrue(Live2dPolicy.isAllowedNavigation("https://viewer.example.com:443/live2d/index.html?m=1#idle", httpsTarget))
        assertTrue(Live2dPolicy.isAllowedNavigation("https://viewer.example.com/live2d/sub/page.html", httpsTarget))

        // Blocked navigations for HTTPS target
        assertFalse(Live2dPolicy.isAllowedNavigation("https://other.example.com/live2d/index.html", httpsTarget))
        assertFalse(Live2dPolicy.isAllowedNavigation("http://viewer.example.com/live2d/index.html", httpsTarget)) // scheme downgrade
        assertFalse(Live2dPolicy.isAllowedNavigation("https://viewer.example.com:8443/live2d/index.html", httpsTarget)) // different port
        assertFalse(Live2dPolicy.isAllowedNavigation("https://viewer.example.com/other/page.html", httpsTarget)) // outside base dir
        assertFalse(Live2dPolicy.isAllowedNavigation("https://viewer.example.com/live2d/../other/page.html", httpsTarget)) // traversal
        assertFalse(Live2dPolicy.isAllowedNavigation("https://viewer.example.com/live2d/%2e%2e/other/page.html", httpsTarget)) // encoded traversal
        assertFalse(Live2dPolicy.isAllowedNavigation("https://viewer.example.com/live2d/..%2fother/page.html", httpsTarget)) // encoded slash
        assertFalse(Live2dPolicy.isAllowedNavigation(localFileUrl, httpsTarget))

        // Subresources for HTTPS target: allow HTTPS CDN/same-origin, block HTTP and ALL file://
        assertTrue(Live2dPolicy.isAllowedResource("https://cdn.jsdelivr.net/npm/pixi.js", isForMainFrame = false, target = httpsTarget))
        assertTrue(Live2dPolicy.isAllowedResource("https://viewer.example.com/assets/eve.moc3", isForMainFrame = false, target = httpsTarget))
        assertFalse(Live2dPolicy.isAllowedResource("http://viewer.example.com/assets/eve.moc3", isForMainFrame = false, target = httpsTarget))
        assertFalse(Live2dPolicy.isAllowedResource(localFileUrl, isForMainFrame = false, target = httpsTarget))

        // HTTP target (e.g. local viewer server)
        val httpTarget = Live2dPolicy.resolveTarget(
            url = "http://127.0.0.1:8080/live2d",
            path = null,
            workspaceRoot = ws,
        )
        assertTrue(Live2dPolicy.isAllowedNavigation("http://127.0.0.1:8080/live2d", httpTarget))
        assertTrue(Live2dPolicy.isAllowedNavigation("http://127.0.0.1:8080/live2d/", httpTarget))
        assertTrue(Live2dPolicy.isAllowedNavigation("http://127.0.0.1:8080/live2d/index.html", httpTarget))
        assertFalse(Live2dPolicy.isAllowedNavigation("http://127.0.0.1:8080/live2d-evil/index.html", httpTarget))
        assertFalse(Live2dPolicy.isAllowedNavigation("http://127.0.0.1:9090/live2d/", httpTarget))
        assertFalse(Live2dPolicy.isAllowedNavigation("https://evil.example/", httpTarget))

        // Subresources for HTTP target: allow same-origin HTTP + HTTPS CDN, block third-party HTTP and ALL file://
        assertTrue(Live2dPolicy.isAllowedResource("http://127.0.0.1:8080/live2d/model/eve.moc3", isForMainFrame = false, target = httpTarget))
        assertTrue(Live2dPolicy.isAllowedResource("https://cdn.jsdelivr.net/npm/pixi.js", isForMainFrame = false, target = httpTarget))
        assertFalse(Live2dPolicy.isAllowedResource("http://other.example.com/evil.js", isForMainFrame = false, target = httpTarget))
        assertFalse(Live2dPolicy.isAllowedResource(localFileUrl, isForMainFrame = false, target = httpTarget))
    }
}
