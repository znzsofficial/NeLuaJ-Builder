package com.nekolaska.data

import com.nekolaska.utils.CompileUtil
import com.nekolaska.ktx.io.InitConfigLock
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING

internal class StaleInitConfigException(cause: Exception? = null) :
    IOException("init.lua changed on disk. Reload it before saving or building.", cause)

internal class InitConfigFile private constructor(
    private val file: File,
    private var document: InitConfigDocument
) {
    private val project = requireNotNull(file.parentFile)
    var draft: ProjectInitValues = document.values
    val isDirty: Boolean get() = draft != document.values

    fun validationErrors(): List<InitConfigIssue> = document.validationErrors()

    fun requireUnchanged() {
        val latest = try {
            InitConfigContract.readSource(file)
        } catch (error: Exception) {
            throw StaleInitConfigException(error)
        }
        if (latest != document.source) throw StaleInitConfigException()
    }

    fun save() = synchronized(publishLock) {
        requireUnchanged()
        val edited = document.edit(draft)
        if (edited === document) {
            draft = document.values
            return@synchronized
        }

        CompileUtil.prepareInit(edited.source)
        val temp = File.createTempFile(".init-", ".tmp", project)
        try {
            temp.outputStream().use { stream ->
                stream.write(edited.source.toByteArray(Charsets.UTF_8))
                stream.fd.sync()
            }
            InitConfigLock.withLock(file.toPath()) {
                requireUnchanged()
                Files.move(temp.toPath(), file.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
            }
            document = edited
            draft = edited.values
        } finally {
            temp.delete()
        }
    }

    companion object {
        private val publishLock = Any()

        fun open(file: File): InitConfigFile {
            val target = file.absoluteFile
            val raw = InitConfigContract.readSource(target)
            val project = requireNotNull(target.parentFile)
            val document = InitConfigContract.read(raw, project.name)
            CompileUtil.prepareInit(document.source)
            return InitConfigFile(target, document)
        }
    }
}
