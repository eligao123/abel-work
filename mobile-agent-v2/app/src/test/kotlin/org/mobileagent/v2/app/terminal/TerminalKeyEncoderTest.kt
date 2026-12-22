package org.mobileagent.v2.app.terminal

import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class TerminalKeyEncoderTest {

    @Test
    fun encodesStandardSpecialAndNavigationKeys() {
        assertArrayEquals(byteArrayOf(0x1B), TerminalKeyEncoder.encodeSpecialKey(TerminalSpecialKey.ESC))
        assertArrayEquals(byteArrayOf(0x09), TerminalKeyEncoder.encodeSpecialKey(TerminalSpecialKey.TAB))
        assertArrayEquals(byteArrayOf(0x0D), TerminalKeyEncoder.encodeSpecialKey(TerminalSpecialKey.ENTER))
        assertArrayEquals(byteArrayOf(0x7F), TerminalKeyEncoder.encodeSpecialKey(TerminalSpecialKey.BACKSPACE))
        assertArrayEquals("\u001B[A".toByteArray(), TerminalKeyEncoder.encodeSpecialKey(TerminalSpecialKey.UP))
        assertArrayEquals("\u001B[B".toByteArray(), TerminalKeyEncoder.encodeSpecialKey(TerminalSpecialKey.DOWN))
        assertArrayEquals("\u001B[C".toByteArray(), TerminalKeyEncoder.encodeSpecialKey(TerminalSpecialKey.RIGHT))
        assertArrayEquals("\u001B[D".toByteArray(), TerminalKeyEncoder.encodeSpecialKey(TerminalSpecialKey.LEFT))
        assertArrayEquals("\u001B[H".toByteArray(), TerminalKeyEncoder.encodeSpecialKey(TerminalSpecialKey.HOME))
        assertArrayEquals("\u001B[F".toByteArray(), TerminalKeyEncoder.encodeSpecialKey(TerminalSpecialKey.END))
        assertArrayEquals("\u001B[5~".toByteArray(), TerminalKeyEncoder.encodeSpecialKey(TerminalSpecialKey.PAGE_UP))
        assertArrayEquals("\u001B[6~".toByteArray(), TerminalKeyEncoder.encodeSpecialKey(TerminalSpecialKey.PAGE_DOWN))
    }

    @Test
    fun encodesCtrlAndAltCombinationsDeterministically() {
        assertArrayEquals(byteArrayOf(0x01), TerminalKeyEncoder.encodeChar('a', ctrl = true))
        assertArrayEquals(byteArrayOf(0x03), TerminalKeyEncoder.encodeChar('c', ctrl = true))
        assertArrayEquals(byteArrayOf(0x03), TerminalKeyEncoder.encodeChar('C', ctrl = true))
        assertArrayEquals(byteArrayOf(0x04), TerminalKeyEncoder.encodeChar('d', ctrl = true))
        assertArrayEquals(byteArrayOf(0x1A), TerminalKeyEncoder.encodeChar('z', ctrl = true))

        assertArrayEquals(byteArrayOf(0x1B, 'x'.code.toByte()), TerminalKeyEncoder.encodeChar('x', alt = true))
        assertArrayEquals(
            byteArrayOf(0x1B, 0x03),
            TerminalKeyEncoder.encodeChar('c', ctrl = true, alt = true),
        )
        assertArrayEquals(
            "\u001B[1;5A".toByteArray(),
            TerminalKeyEncoder.encodeSpecialKey(TerminalSpecialKey.UP, ctrl = true),
        )
    }

    @Test
    fun oneShotModifierStateArmsAndAutoResetsAfterSingleEmission() {
        val state = OneShotModifierState()
        assertFalse(state.snapshot().ctrlArmed)
        assertFalse(state.snapshot().altArmed)

        // Arm CTRL -> emits Ctrl+C (0x03) on next char and immediately resets.
        assertTrue(state.toggleCtrl().ctrlArmed)
        assertArrayEquals(byteArrayOf(0x03), state.consumeForChar('c'))
        assertFalse(state.snapshot().ctrlArmed)
        // Subsequent 'c' emits literal 'c'.
        assertArrayEquals(byteArrayOf('c'.code.toByte()), state.consumeForChar('c'))

        // Arm ALT -> emits ESC+'x' on text commit and immediately resets.
        assertTrue(state.toggleAlt().altArmed)
        assertArrayEquals(byteArrayOf(0x1B, 'x'.code.toByte()), state.consumeForText("x"))
        assertFalse(state.snapshot().altArmed)
        assertArrayEquals("x".toByteArray(), state.consumeForText("x"))

        // Empty text does NOT accidentally disarm CTRL.
        assertTrue(state.toggleCtrl().ctrlArmed)
        assertArrayEquals(ByteArray(0), state.consumeForText(""))
        assertTrue(state.snapshot().ctrlArmed)
        assertArrayEquals(byteArrayOf(0x04), state.consumeForChar('d'))
        assertFalse(state.snapshot().ctrlArmed)
    }
}
