package com.nekolaska.utils

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.luaj.Lua
import org.luaj.LuaError
import org.luaj.compiler.DumpState
import org.luaj.lib.jse.JsePlatform
import java.io.IOException

class CompileUtilTest {
    @get:Rule
    val temp = TemporaryFolder()

    @Test
    fun compilesTryWithLocalLoopBreakForLegacyBase() {
        val input = temp.newFile("ordinary.lua").apply {
            writeText(
                """
                try
                    while true do break end
                finally
                    local done = true
                end
                """.trimIndent()
            )
        }

        CompileUtil.dump(input)

        assertEquals(0x1b, input.inputStream().use { it.read() })
    }

    @Test
    fun nestedTryLoopTransferRequiresSupportedAbiBeforeReplacingSource() {
        val source = """
            local function demo()
                while true do
                    try
                        break
                    finally
                        local done = true
                    end
                end
            end
        """.trimIndent()
        val input = temp.newFile("nested.lua").apply { writeText(source) }

        for (unsupportedAbi in listOf(0, 2)) {
            val error = assertThrows(IOException::class.java) {
                CompileUtil.dump(input, baseTryLoopTransferAbi = unsupportedAbi)
            }
            assertTrue(error.message.orEmpty().contains("try-loop transfer ABI 1"))
            assertEquals(source, input.readText())
        }

        CompileUtil.dump(input, baseTryLoopTransferAbi = 1)

        assertEquals(0x1b, input.inputStream().use { it.read() })
    }

    @Test
    fun ignoresInlineWordsThatMatchTransferInstructions() {
        val prototype = JsePlatform.standardGlobals().load("return 0").checkclosure().c
        val flaggedReturn = Lua.OP_RETURN or (Lua.TRY_BREAK shl Lua.POS_C)
        val flaggedCall = Lua.OP_TCALL or (Lua.TCALL_TRANSFER shl Lua.POS_B)
        prototype.d = intArrayOf(Lua.OP_SETLIST, flaggedReturn, Lua.OP_LOADKX, flaggedCall, Lua.OP_RETURN)
        val input = temp.newFile("inline.lua")
        input.outputStream().use { DumpState.dump(prototype, it, true) }

        CompileUtil.dump(input)

        assertEquals(0x1b, input.inputStream().use { it.read() })
    }

    @Test
    fun rejectsTruncatedBinaryChunkEvenWithoutDumping() {
        val input = temp.newFile("truncated.luac").apply {
            writeBytes(byteArrayOf(0x1b, 'L'.code.toByte(), 'u'.code.toByte(), 'a'.code.toByte()))
        }

        assertThrows(LuaError::class.java) { CompileUtil.loadScript(input, input.name, stripBom = false) }
    }
}
