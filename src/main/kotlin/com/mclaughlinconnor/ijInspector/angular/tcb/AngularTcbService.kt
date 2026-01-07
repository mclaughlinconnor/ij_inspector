package com.mclaughlinconnor.ijInspector.angular.tcb

import com.intellij.openapi.components.Service
import com.intellij.openapi.project.Project
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import com.intellij.util.concurrency.annotations.RequiresReadLock

@Service(Service.Level.PROJECT)
class AngularTcbService(private val project: Project) {

    private val tcbCache = ConcurrentHashMap<String, Angular2TranspiledDirectiveFileBuilder.TranspiledDirectiveFile>()

    @RequiresReadLock
    fun getTcb(context: PsiElement): Angular2TranspiledDirectiveFileBuilder.TranspiledDirectiveFile? {
        val directiveFile = Angular2TranspiledDirectiveFileBuilder.findDirectiveFile(context)
            ?: return null
        return Angular2TranspiledDirectiveFileBuilder.getTranspiledDirectiveFile(directiveFile)
    }

    @RequiresReadLock
    fun getTcbForFile(file: PsiFile): Angular2TranspiledDirectiveFileBuilder.TranspiledDirectiveFile? {
         val directiveFile = Angular2TranspiledDirectiveFileBuilder.findDirectiveFile(file) ?: file
         return Angular2TranspiledDirectiveFileBuilder.getTranspiledDirectiveFile(directiveFile)
    }

    @RequiresReadLock
    fun generateAndCacheTcb(file: PsiFile) {
        val tcb = getTcbForFile(file)
        if (tcb != null) {
            val path = file.virtualFile.path
            tcbCache[path] = tcb
            println("TCB generated and cached for: $path")
        }
    }

    fun getCachedTcb(path: String): Angular2TranspiledDirectiveFileBuilder.TranspiledDirectiveFile? {
        return tcbCache[path]
    }
}
