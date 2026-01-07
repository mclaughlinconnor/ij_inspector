package com.mclaughlinconnor.ijInspector.languageService

import com.intellij.codeInsight.daemon.DaemonCodeAnalyzer
import com.intellij.codeInsight.daemon.impl.DaemonCodeAnalyzerImpl
import com.intellij.codeInsight.daemon.impl.HighlightInfo
import com.intellij.codeInspection.InspectionProfile
import com.intellij.lang.annotation.HighlightSeverity
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.editor.Document
import com.intellij.openapi.fileEditor.FileEditor
import com.intellij.openapi.project.Project
import com.intellij.psi.PsiDocumentManager
import com.intellij.psi.PsiFile
import com.intellij.psi.PsiManager
import com.intellij.util.messages.MessageBusConnection
import com.mclaughlinconnor.ijInspector.lsp.*
import com.mclaughlinconnor.ijInspector.rpc.Connection
import com.mclaughlinconnor.ijInspector.rpc.MessageFactory
import com.mclaughlinconnor.ijInspector.utils.offsetsToLspRange
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.launch
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList

class DiagnosticService(
    private val myProject: Project,
    private val myConnection: Connection,
    private val documentService: DocumentService,
    private val inlayHintService: InlayHintService,
) {
    private val messageFactory = MessageFactory()
    private val myApplication = ApplicationManager.getApplication()
    private var messageBusConnection: MessageBusConnection? = null

    private val pendingFiles = ConcurrentHashMap.newKeySet<PsiFile>()
    private val refreshDiagnosticsFlow = MutableSharedFlow<Unit>(replay = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)

    init {
        CoroutineScope(Dispatchers.Default).launch {
            handleDiagnosticsUpdate()
        }
    }

    fun startListening() {
        if (messageBusConnection != null) return

        val connection = myProject.messageBus.connect()
        connection.subscribe(DaemonCodeAnalyzer.DAEMON_EVENT_TOPIC, object : DaemonCodeAnalyzer.DaemonListener {
            override fun daemonFinished(fileEditors: Collection<FileEditor>) {
                val files = fileEditors.mapNotNull { it.file }.mapNotNull { virtualFile ->
                     if (virtualFile.isValid) {
                         // Read action might be needed if called from random thread, but typically findFile is safe-ish or we wrap later
                         // DaemonListener is called in background. Safe to schedule update.
                         // Use runReadAction just in case for PsiManager access if not sure
                         myApplication.runReadAction<PsiFile?> {
                             if (virtualFile.isValid) PsiManager.getInstance(myProject).findFile(virtualFile) else null
                         }
                     } else null
                }
                triggerDiagnostics(files)
            }
        })
        messageBusConnection = connection
        println("DiagnosticService started listening")
    }

    fun stopListening() {
        messageBusConnection?.disconnect()
        messageBusConnection = null
        println("DiagnosticService stopped listening")
    }

    fun triggerDiagnostics(files: List<PsiFile>, timeoutMillis: Long = 0) {
        if (files.isEmpty()) return
        pendingFiles.addAll(files)
        refreshDiagnosticsFlow.tryEmit(Unit)
    }

    @OptIn(FlowPreview::class)
    private suspend fun handleDiagnosticsUpdate() {
        refreshDiagnosticsFlow
            .debounce(250)
            .collect {
                val filesToProcess = pendingFiles.toList()
                pendingFiles.removeAll(filesToProcess.toSet())

                if (filesToProcess.isEmpty()) return@collect

                myApplication.invokeLater {
                    for (file in filesToProcess) {
                        if (!file.isValid) continue
                        
                        // Check if file is still open? DocumentService tracks open files. 
                        // But publishDiagnostics is stateless regarding tracking, passing connection.
                        
                        val document = PsiDocumentManager.getInstance(myProject).getDocument(file) ?: continue
                        
                        var highlights: List<HighlightInfo> = emptyList()
                        myApplication.runReadAction {
                            @Suppress("UnstableApiUsage")
                            highlights = DaemonCodeAnalyzerImpl.getHighlights(
                                document,
                                null, // All severities
                                myProject
                            )
                        }

                        val diagnostics = highlights.mapNotNull { 
                            constructDiagnostic(null, it, document) 
                        }

                        publishDiagnostics(documentService, myConnection, file, diagnostics)
                    }
                }
            }
    }

    fun publishDiagnosticsWithoutNameInRange(document: Document, range: Range, name: String) {
        // Not implemented yet, usually requires storing last diagnostics state
    }

    companion object {
        private val messageFactory = com.mclaughlinconnor.ijInspector.rpc.MessageFactory()

        fun constructDiagnostic(
            profile: InspectionProfile?,
            highlighter: HighlightInfo,
            document: Document,
        ): Diagnostic? {
            val severity = when (highlighter.severity) {
                HighlightSeverity.ERROR -> DiagnosticSeverityEnum.Error
                HighlightSeverity.WARNING -> DiagnosticSeverityEnum.Warning
                HighlightSeverity.WEAK_WARNING -> DiagnosticSeverityEnum.Hint
                HighlightSeverity.INFORMATION -> DiagnosticSeverityEnum.Information
                HighlightSeverity.INFO -> DiagnosticSeverityEnum.Information
                HighlightSeverity.GENERIC_SERVER_ERROR_OR_WARNING -> DiagnosticSeverityEnum.Warning
                else -> return null // Ignore other severities
            }

            val range = offsetsToLspRange(document, Pair(highlighter.startOffset, highlighter.endOffset))
            
            return Diagnostic(
                range = range,
                severity = severity,
                code = highlighter.inspectionToolId,
                message = highlighter.description ?: "",
                source = "IntelliJ"
            )
        }

        fun publishDiagnostics(
            documentService: DocumentService,
            connection: Connection,
            file: PsiFile,
            diagnostics: List<Diagnostic>,
            saveDiagnostics: Boolean = true,
        ) {
            if (saveDiagnostics) {
                documentService.updateDiagnostics(file, diagnostics)
            }

            val params = PublishDiagnosticsParams(
                uri = "file://" + file.virtualFile.path,
                diagnostics = diagnostics
            )
            val notification = Notification("textDocument/publishDiagnostics", params)
            connection.write(messageFactory.newMessage(notification))
        }
    }
}
