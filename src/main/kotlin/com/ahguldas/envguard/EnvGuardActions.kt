package com.ahguldas.envguard

import com.intellij.ide.BrowserUtil
import com.intellij.lang.ASTNode
import com.intellij.lang.folding.FoldingBuilderEx
import com.intellij.lang.folding.FoldingDescriptor
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.editor.Document
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.fileEditor.TextEditor
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.util.TextRange
import com.intellij.openapi.vfs.VfsUtil
import com.intellij.psi.PsiElement
import java.io.File

private val ENV_LINE_REGEX = Regex("""^(\s*(?:export\s+)?)([A-Za-z_][A-Za-z0-9_.-]*)(\s*=\s*)(.+)$""")
private val SECRET_KEY_REGEX = Regex("""(secret|token|key|pass|pwd|auth|private|cert|webhook|dsn|database_url|db_url|stripe|openai|anthropic|aws|smtp|slack|github|polar|shopify)""", RegexOption.IGNORE_CASE)

private val LEAK_RULES = listOf(
    "AWS Access Key" to Regex("""\b(AKIA|ASIA)[0-9A-Z]{16}\b"""),
    "Stripe Live Key" to Regex("""\bsk_live_[0-9a-zA-Z]{20,}\b"""),
    "OpenAI API Key" to Regex("""\bsk-(?:proj-|svcacct-)?[0-9a-zA-Z_-]{32,}\b"""),
    "Anthropic API Key" to Regex("""\bsk-ant-[0-9a-zA-Z_-]{24,}\b"""),
    "GitHub Token" to Regex("""\b(ghp|gho|ghu|ghs|ghr)_[0-9a-zA-Z]{30,}\b"""),
    "Slack Token" to Regex("""\bxox[baprs]-[0-9a-zA-Z-]{16,}\b"""),
    "Private Key Block" to Regex("""-----BEGIN (?:RSA |EC |OPENSSH )?PRIVATE KEY-----"""),
    "DB URL w/ Password" to Regex("""\b(?:postgres(?:ql)?|mysql|mongodb(?:\+srv)?|redis)://[^:\s'"]+:[^@\s'"]{4,}@[^\s'"]+""", RegexOption.IGNORE_CASE)
)

fun isTargetEnvFile(name: String?): Boolean {
    if (name.isNullOrBlank()) return false
    val low = name.lowercase()
    if (low.contains("example") || low.contains("sample") || low.contains("template")) return false
    return low == ".env" || low.startsWith(".env.") || low.endsWith(".env")
}

class EnvGuardFoldingBuilder : FoldingBuilderEx() {
    override fun buildFoldRegions(root: PsiElement, document: Document, quick: Boolean): Array<FoldingDescriptor> {
        val vfile = root.containingFile?.virtualFile ?: return emptyArray()
        if (!isTargetEnvFile(vfile.name)) return emptyArray()

        val descriptors = mutableListOf<FoldingDescriptor>()
        val lineCount = document.lineCount
        for (i in 0 until lineCount) {
            val start = document.getLineStartOffset(i)
            val end = document.getLineEndOffset(i)
            val line = document.getText(TextRange(start, end))
            if (line.trim().isEmpty() || line.trim().startsWith("#")) continue
            val m = ENV_LINE_REGEX.matchEntire(line) ?: continue
            val valOffset = m.groups[4]!!.range.first
            val valEnd = m.groups[4]!!.range.last + 1
            if (valEnd - valOffset < 2) continue
            val range = TextRange(start + valOffset, start + valEnd)
            descriptors.add(FoldingDescriptor(root.node, range, null, "••••••••••••"))
        }
        return descriptors.toTypedArray()
    }

    override fun getPlaceholderText(node: ASTNode): String = "••••••••••••"
    override fun isCollapsedByDefault(node: ASTNode): Boolean = EnvGuardStateService.getInstance().isMaskEnabled()
}

class ToggleEnvMaskAction : AnAction() {
    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        val enabled = EnvGuardStateService.getInstance().toggleMask()
        val editors = FileEditorManager.getInstance(project).allEditors.filterIsInstance<TextEditor>()
        for (te in editors) {
            val file = te.file ?: continue
            if (!isTargetEnvFile(file.name)) continue
            val editor = te.editor
            editor.foldingModel.runBatchFoldingOperation {
                for (region in editor.foldingModel.allFoldRegions) {
                    if (region.placeholderText == "••••••••••••") {
                        region.isExpanded = !enabled
                    }
                }
            }
        }
        Messages.showInfoMessage(
            project,
            if (enabled) "EnvGuard Privacy Mode ON — .env secret values are masked." else "EnvGuard Privacy Mode OFF — .env values are visible.",
            "EnvGuard"
        )
    }
}

class GenerateEnvExampleAction : AnAction() {
    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        val vfile = e.getData(CommonDataKeys.VIRTUAL_FILE)
        val doc = e.getData(CommonDataKeys.EDITOR)?.document
        if (vfile == null || doc == null) {
            Messages.showWarningDialog(project, "Open a .env file first to generate a safe .env.example.", "EnvGuard")
            return
        }
        val safeLines = doc.text.lines().map { line ->
            val t = line.trim()
            if (t.isEmpty() || t.startsWith("#")) line
            else {
                val m = ENV_LINE_REGEX.matchEntire(line)
                if (m == null) line
                else {
                    val prefix = m.groupValues[1]
                    val key = m.groupValues[2]
                    val sep = m.groupValues[3]
                    val valClean = m.groupValues[4].trim().trim('"', '\'')
                    val placeholder = when {
                        valClean.equals("true", true) || valClean.equals("false", true) -> valClean.lowercase()
                        valClean.matches(Regex("""\d{1,5}""")) && !SECRET_KEY_REGEX.containsMatchIn(key) -> valClean
                        else -> "your_${key.lowercase()}_here"
                    }
                    "$prefix$key$sep$placeholder"
                }
            }
        }.joinToString("\n")

        val outFile = File(vfile.parent.path, ".env.example")
        outFile.writeText(safeLines, Charsets.UTF_8)
        VfsUtil.markDirtyAndRefresh(true, false, false, outFile)
        Messages.showInfoMessage(project, "Generated safe ${outFile.absolutePath} with all secrets stripped.", "EnvGuard")
    }
}

class ScanWorkspaceLeaksAction : AnAction() {
    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        val svc = EnvGuardStateService.getInstance()
        if (!svc.isPro()) {
            val choice = Messages.showYesNoDialog(
                project,
                "Workspace Secret Leak Scanner is an EnvGuard Pro feature ($19/year via Polar.sh).\n\nOpen Polar checkout page to get your Pro license key?",
                "EnvGuard Pro",
                "Get Pro ($19/yr)",
                "Cancel",
                null
            )
            if (choice == Messages.YES) {
                BrowserUtil.browse(EnvGuardStateService.PRO_CHECKOUT_URL)
            }
            return
        }
        val basePath = project.basePath ?: return
        val hits = scanDirectory(File(basePath))
        val msg = if (hits.isEmpty()) {
            "Zero hardcoded secrets detected in project source files."
        } else {
            "Found ${hits.size} potential secret leak(s):\n\n" + hits.take(25).joinToString("\n")
        }
        Messages.showInfoMessage(project, msg, "EnvGuard Secret Leak Scan")
    }

    private fun scanDirectory(root: File): List<String> {
        val skipDirs = setOf(".git", "node_modules", "build", "dist", ".gradle", ".idea", "target", ".venv")
        val exts = setOf("kt", "java", "js", "ts", "tsx", "py", "json", "yml", "yaml", "properties", "toml", "sh", "php", "go", "rb")
        val results = mutableListOf<String>()
        root.walkTopDown()
            .onEnter { it.name !in skipDirs }
            .filter { it.isFile && it.extension.lowercase() in exts && it.length() < 512_000 }
            .take(1500)
            .forEach { file ->
                val rel = file.relativeTo(root).path
                file.readLines().forEachIndexed { idx, line ->
                    if (line.length <= 2000 && !line.contains("envguard-ignore")) {
                        for ((name, rx) in LEAK_RULES) {
                            if (rx.containsMatchIn(line) && !line.contains("example", true) && !line.contains("placeholder", true)) {
                                results.add("[$name] $rel:${idx + 1}")
                            }
                        }
                    }
                }
            }
        return results
    }
}

class ActivateProAction : AnAction() {
    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        val svc = EnvGuardStateService.getInstance()
        if (svc.isPro()) {
            val res = Messages.showYesNoDialog(project, "EnvGuard Pro is active. Deactivate license on this machine?", "EnvGuard Pro", "Deactivate", "Keep Active", null)
            if (res == Messages.YES) svc.deactivatePro()
            return
        }
        val key = Messages.showInputDialog(project, "Paste your Polar.sh EnvGuard Pro license key:", "Activate EnvGuard Pro ($19/yr)", null)
        if (key.isNullOrBlank()) return
        val (ok, msg) = svc.validateAndActivatePolarKey(key)
        if (ok) Messages.showInfoMessage(project, msg, "EnvGuard Pro")
        else Messages.showErrorDialog(project, msg, "EnvGuard Pro")
    }
}
