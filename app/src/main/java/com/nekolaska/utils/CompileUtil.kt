package com.nekolaska.utils

import com.nekolaska.data.InitConfigIssue
import com.nekolaska.ktx.io.replaceWith
import org.luaj.Lua
import org.luaj.LuaError
import org.luaj.Prototype
import org.luaj.compiler.DumpState
import org.luaj.lib.jse.JsePlatform
import java.io.File
import java.io.IOException

object CompileUtil {
    private const val TRY_LOOP_TRANSFER_ABI = 1
    private val globals by lazy { JsePlatform.standardGlobals() }
    private val initSyntaxLocation = Regex("""^(?:@?init\.lua:)?(\d+):\s*""")

    @Synchronized
    internal fun loadScript(file: File, name: String, stripBom: Boolean): Prototype =
        file.inputStream().buffered().use { stream ->
            if (stripBom) {
                stream.mark(3)
                if (stream.read() != 0xef || stream.read() != 0xbb || stream.read() != 0xbf) stream.reset()
            }
            // Load text or a binary chunk without invoking it.
            globals.load(stream, "@$name", "bt", globals).checkclosure().c
        }

    @Synchronized
    internal fun loadInit(source: String): Prototype =
        try {
            source.removePrefix("\uFEFF").byteInputStream(Charsets.UTF_8).use { stream ->
                globals.load(stream, "@init.lua", "t", globals).checkclosure().c
            }
        } catch (error: LuaError) {
            val message = error.message ?: "Invalid Lua syntax"
            val match = initSyntaxLocation.find(message)
            val line = match?.groupValues?.get(1)?.toIntOrNull() ?: 0
            val detail = if (match == null) message else message.removeRange(match.range)
            throw IOException(InitConfigIssue(null, line, 0, detail).toString(), error)
        } catch (error: StackOverflowError) {
            throw IOException("init.lua: Configuration is nested too deeply", error)
        }

    internal fun prepareInit(source: String) {
        loadInit(source)
    }

    internal fun checkCompatibility(prototype: Prototype, fileName: String, baseTryLoopTransferAbi: Int) {
        if (baseTryLoopTransferAbi != TRY_LOOP_TRANSFER_ABI && usesTryLoopTransfer(prototype)) {
            throw IOException(
                "$fileName: break or continue across a try block requires a NeLuaJ+ base APK " +
                    "with try-loop transfer ABI $TRY_LOOP_TRANSFER_ABI."
            )
        }
    }

    private fun usesTryLoopTransfer(prototype: Prototype): Boolean {
        // The bundled Luaj++ ABI uses d for instructions and e for nested prototypes.
        val code = prototype.d
        var index = 0
        while (index < code.size) {
            val instruction = code[index++]
            when (Lua.GET_OPCODE(instruction)) {
                Lua.OP_TCALL -> if ((Lua.GETARG_B(instruction) and Lua.TCALL_TRANSFER) != 0) return true
                Lua.OP_RETURN -> {
                    val kind = Lua.GETARG_C(instruction)
                    if (kind == Lua.TRY_BREAK || kind == Lua.TRY_CONTINUE) return true
                }
                // These instructions consume the next word as data.
                Lua.OP_LOADKX -> index++
                Lua.OP_SETLIST -> if (Lua.GETARG_C(instruction) == 0) index++
            }
        }
        return prototype.e.any(::usesTryLoopTransfer)
    }

    internal fun dumpTo(prototype: Prototype, output: File) {
        output.outputStream().buffered().use { DumpState.dump(prototype, it, true) }
    }

    /**
     * 将 .lua 文件编译为字节码并原地替换。
     * 使用临时文件写入，成功后再替换原文件，避免编译失败时丢失源文件。
     */
    fun dump(input: File, baseTryLoopTransferAbi: Int = 0) {
        val prototype = loadScript(input, input.absolutePath, stripBom = true)
        checkCompatibility(prototype, input.name, baseTryLoopTransferAbi)
        val tempFile = File.createTempFile("lua-", ".tmp", input.parentFile)
        try {
            dumpTo(prototype, tempFile)
            input.replaceWith(tempFile)
        } finally {
            tempFile.delete()
        }
    }
}
