package com.mclaughlinconnor.ijInspector.languageService

class DiagnosticService(
    private val myProject: Project,
    private val myConnection: Connection,
    private val documentService: DocumentService,
    private val inlayHintService: InlayHintService,
) {
    fun triggerDiagnostics(files: List<PsiFile>, timeoutMillis: Long = 0) {
    }

    fun publishDiagnosticsWithoutNameInRange(document: Document, range: Range, name: String) {
    }

    companion object {
        private val messageFactory = com.mclaughlinconnor.ijInspector.rpc.MessageFactory()

        fun constructDiagnostic(
            profile: InspectionProfileImpl,
            highlighter: HighlightInfo,
            document: Document,
        ): Diagnostic {
        }

        fun publishDiagnostics(
            documentService: DocumentService,
            connection: Connection,
            file: PsiFile,
            diagnostics: List<Diagnostic>,
            saveDiagnostics: Boolean = false,
        ) {
        }
    }

}

