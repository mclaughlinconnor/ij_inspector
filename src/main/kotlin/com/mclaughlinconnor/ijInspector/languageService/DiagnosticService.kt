package com.mclaughlinconnor.ijInspector.languageService

import com.intellij.codeInsight.daemon.DaemonCodeAnalyzer
import com.intellij.codeInsight.daemon.HighlightDisplayKey
import com.intellij.codeInsight.daemon.impl.DaemonCodeAnalyzerImpl
import com.intellij.codeInsight.daemon.impl.HighlightInfo
import com.intellij.codeInsight.daemon.impl.MainPassesRunner
import com.intellij.codeInspection.ex.InspectionProfileImpl
import com.intellij.lang.annotation.HighlightSeverity
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.editor.Document
import com.intellij.openapi.editor.colors.CodeInsightColors
import com.intellij.openapi.fileEditor.FileEditor
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.progress.Task
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.findDocument
import com.intellij.profile.codeInspection.InspectionProjectProfileManager
import com.intellij.psi.PsiDocumentManager
import com.intellij.psi.PsiFile
import com.intellij.util.messages.MessageBusConnection
import com.mclaughlinconnor.ijInspector.lsp.*
import com.mclaughlinconnor.ijInspector.rpc.Connection


class DiagnosticService(
    private val myProject: Project,
    private val myConnection: Connection,
    private val documentService: DocumentService,
    private val inlayHintService: InlayHintService,
) {
    private val application = ApplicationManager.getApplication()
    private val profile = InspectionProjectProfileManager.getInstance(myProject).currentProfile

    private lateinit var codeAnalyzer: DaemonCodeAnalyzerImpl
    private var connection: MessageBusConnection? = null

    init {
        application.runReadAction {
            codeAnalyzer = DaemonCodeAnalyzer.getInstance(myProject) as DaemonCodeAnalyzerImpl
            codeAnalyzer.restart("IJ Inspector restart on init")
        }
        startListening()
    }

    fun stopListening() {
        connection?.disconnect()
    }

    fun triggerDiagnostics(files: List<PsiFile>, timeoutMillis: Long = 0) {
        println("Triggering diagnostics for files: ${files.map { it.virtualFile.path }}")
        ProgressManager.getInstance().run(object : Task.Backgroundable(myProject, "Running diagnostics...", false) {
            override fun run(indicator: ProgressIndicator) {
                // MainPassesRunner requires NO read action and runs on background thread (which we are on)
                try {
                    val mainPassesRunner = MainPassesRunner(project, "Running diagnostics...", null)
                    val results = mainPassesRunner.runMainPasses(files.map { it.virtualFile })

                    // Process results and publish diagnostics
                    for ((document, highlights) in results) {
                        application.invokeLater {
                            application.runReadAction {
                                if (myProject == null) {
                                    return@runReadAction
                                }
                                if (myProject!!.isDisposed) {
                                    return@runReadAction
                                }

                                val psiFile = PsiDocumentManager.getInstance(myProject!!).getPsiFile(document)
                                    ?: return@runReadAction

                                val diagnostics: MutableList<Diagnostic> = mutableListOf()
                                for (highlight in highlights) {
                                    diagnostics.add(constructDiagnostic(profile, highlight, document))
                                }

                                publishDiagnostics(documentService, myConnection, psiFile, diagnostics, true)
                                inlayHintService.instructRefreshInlayHints()
                            }
                        }
                    }
                } catch (e: Exception) {
                    println("Error running diagnostics: $e")
                }
            }
        })
    }


    private fun startListening() {
        connection = myProject.messageBus.connect()

        connection?.subscribe(DaemonCodeAnalyzer.DAEMON_EVENT_TOPIC, object : DaemonCodeAnalyzer.DaemonListener {
            override fun daemonStarting(fileEditors: MutableCollection<out FileEditor>) {
            }

            override fun daemonFinished(fileEditors: MutableCollection<out FileEditor>) {
                onDaemonCompleted(fileEditors)
            }

            override fun daemonCanceled(reason: String, fileEditors: MutableCollection<out FileEditor>) {
                onDaemonCompleted(fileEditors)
            }
        })
    }

    private fun onDaemonCompleted(fileEditors: MutableCollection<out FileEditor>) {
        for (fileEditor in fileEditors) {
            application.invokeLater {
                application.runReadAction {
                    // Can be slow to get called, so make sure the project is still there
                    if (myProject.isDisposed) {
                        return@runReadAction
                    }

                    val document = fileEditor.file.findDocument() ?: return@runReadAction
                    val psiFile = PsiDocumentManager.getInstance(myProject).getPsiFile(document) ?: return@runReadAction

                    val highlights = getHighlights(document)
                    val diagnostics: MutableList<Diagnostic> = mutableListOf()
                    for (highlight in highlights) {
                        diagnostics.add(constructDiagnostic(profile, highlight, document))
                    }

                    publishDiagnostics(documentService, myConnection, psiFile, diagnostics, true)
                    inlayHintService.instructRefreshInlayHints()
                }
            }
        }
    }

    fun publishDiagnosticsWithoutNameInRange(document: Document, range: Range, name: String) {
        val startOffset = document.getLineStartOffset(range.start.line)
        val endOffset = document.getLineEndOffset(range.end.line)

        application.invokeLater {
            application.runReadAction {
                val psiFile = PsiDocumentManager.getInstance(myProject).getPsiFile(document) ?: return@runReadAction

                val diagnostics: MutableList<Diagnostic> = mutableListOf()
                val highlights = getHighlights(document)
                for (highlight in highlights) {
                    if (highlight.description == name && startOffset <= highlight.endOffset && endOffset >= highlight.startOffset) {
                        continue
                    }

                    diagnostics.add(constructDiagnostic(profile, highlight, document))
                }

                publishDiagnostics(documentService, myConnection, psiFile, diagnostics, true)
            }
        }
    }

    private fun getHighlights(document: Document): MutableList<HighlightInfo> {
        return DaemonCodeAnalyzerImpl.getHighlights(
            document,
            HighlightSeverity.GENERIC_SERVER_ERROR_OR_WARNING,
            myProject
        )
    }

    companion object {
        private val messageFactory = com.mclaughlinconnor.ijInspector.rpc.MessageFactory()

        fun constructDiagnostic(
            profile: InspectionProfileImpl,
            highlighter: HighlightInfo,
            document: Document,
        ): Diagnostic {
            var severity = DiagnosticSeverityEnum.Information

            val message: String = highlighter.description ?: "" // can somehow be null without types saying so
            val toolName: String? = highlighter.inspectionToolId
            if (toolName != null) {
                val displayKey = HighlightDisplayKey.findById(toolName)
                if (displayKey != null) {
                    severity = convertSeverity(profile.getErrorLevel(displayKey, null).severity)
                }
            } else {
                severity = convertSeverity(highlighter.severity)
            }

            val startOffset = highlighter.highlighter.startOffset
            val endOffset = highlighter.highlighter.endOffset

            val startLine = document.getLineNumber(startOffset)
            val endLine = document.getLineNumber(endOffset)

            val startLinePosition = startOffset - document.getLineStartOffset(startLine)
            val endLinePosition = endOffset - document.getLineStartOffset(endLine)

            val startPosition = Position(startLine, startLinePosition)
            val endPosition = Position(endLine, endLinePosition)

            var tags: List<DiagnosticTag>? = null
            if (highlighter.type.attributesKey == CodeInsightColors.NOT_USED_ELEMENT_ATTRIBUTES) {
                tags = listOf(DiagnosticTagEnum.Unnecessary)
            } else if (highlighter.type.attributesKey == CodeInsightColors.DEPRECATED_ATTRIBUTES) {
                tags = listOf(DiagnosticTagEnum.Deprecated)
            }

            return Diagnostic(
                Range(startPosition, endPosition),
                severity,
                code = toolName,
                codeDescription = null,
                message,
                tags = tags,
                relatedInformation = null,
                data = null
            )
        }

        private fun convertSeverity(severity: HighlightSeverity): DiagnosticSeverity {
            @Suppress("DEPRECATION") return when (severity) {
                HighlightSeverity.INFORMATION -> DiagnosticSeverityEnum.Hint
                HighlightSeverity.TEXT_ATTRIBUTES -> DiagnosticSeverityEnum.Information
                HighlightSeverity.GENERIC_SERVER_ERROR_OR_WARNING -> DiagnosticSeverityEnum.Warning
                HighlightSeverity.INFO -> DiagnosticSeverityEnum.Hint
                HighlightSeverity.WEAK_WARNING -> DiagnosticSeverityEnum.Information
                HighlightSeverity.WARNING -> DiagnosticSeverityEnum.Warning
                HighlightSeverity.ERROR -> DiagnosticSeverityEnum.Error
                else -> DiagnosticSeverityEnum.Error
            }
        }

        fun publishDiagnostics(
            documentService: DocumentService,
            connection: Connection,
            file: PsiFile,
            diagnostics: List<Diagnostic>,
            saveDiagnostics: Boolean = false,
        ) {
            if (saveDiagnostics) {
                documentService.updateDiagnostics(file, diagnostics)
            }

            val publishDiagnosticsParams =
                PublishDiagnosticsParams("file://${file.virtualFile.path}", null, diagnostics)
            val notification = Notification("textDocument/publishDiagnostics", publishDiagnosticsParams)
            val message = messageFactory.newMessage(notification)

            connection.write(message)
        }
    }

}

