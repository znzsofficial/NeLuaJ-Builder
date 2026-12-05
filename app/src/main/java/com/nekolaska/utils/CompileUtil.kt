package com.nekolaska.utils

import com.nekolaska.ktx.io.replaceWith
import org.luaj.Lua
import org.luaj.Prototype
import org.luaj.compiler.DumpState
import org.luaj.lib.jse.JsePlatform
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException

object CompileUtil {
    private const val TRY_LOOP_TRANSFER_ABI = 1
    private val globals by lazy { JsePlatform.standardGlobals() }

    private fun compile(file: File, baseTryLoopTransferAbi: Int): ByteArray {
        // Own the stream: the legacy loadfile leaves it open, which can block replacement on Windows.
        val closure = file.inputStream().use { stream ->
            globals.load(stream, "@${file.absolutePath}", "bt", globals).checkclosure()
        }
        if (baseTryLoopTransferAbi != TRY_LOOP_TRANSFER_ABI && usesTryLoopTransfer(closure.c)) {
            throw IOException(
                "${file.name}: break or continue across a try block requires a NeLuaJ+ base APK " +
                    "with try-loop transfer ABI $TRY_LOOP_TRANSFER_ABI."
            )
        }
        return ByteArrayOutputStream().use { stream ->
            DumpState.dump(closure.c, stream, true)
            stream.toByteArray()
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

    /**
     * 将 .lua 文件编译为字节码并原地替换。
     * 使用临时文件写入，成功后再替换原文件，避免编译失败时丢失源文件。
     */
    fun dump(input: File, baseTryLoopTransferAbi: Int = 0) {
        val bytecode = compile(input, baseTryLoopTransferAbi)
        val tempFile = File(input.parent, "${input.name}.tmp")
        try {
            tempFile.writeBytes(bytecode)
            input.replaceWith(tempFile)
        } catch (e: Exception) {
            tempFile.delete() // 清理临时文件
            throw e
        }
    }
}
