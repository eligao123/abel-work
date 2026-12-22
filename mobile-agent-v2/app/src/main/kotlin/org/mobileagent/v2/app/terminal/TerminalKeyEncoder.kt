package org.mobileagent.v2.app.terminal

import java.nio.charset.StandardCharsets

enum class TerminalSpecialKey {
    ESC,
    TAB,
    ENTER,
    BACKSPACE,
    DELETE,
    UP,
    DOWN,
    LEFT,
    RIGHT,
    HOME,
    END,
    PAGE_UP,
    PAGE_DOWN,
}

data class ModifierSnapshot(
    val ctrlArmed: Boolean = false,
    val altArmed: Boolean = false,
)

/**
 * Pure Kotlin deterministic encoder translating physical keys, virtual extra-bar keys,
 * and Ctrl/Alt modifiers into standard ANSI/VT100 byte sequences.
 */
object TerminalKeyEncoder {
    private const val ESC_BYTE: Byte = 0x1B
    private const val TAB_BYTE: Byte = 0x09
    private const val ENTER_BYTE: Byte = 0x0D
    private const val BACKSPACE_BYTE: Byte = 0x7F

    fun encodeSpecialKey(
        key: TerminalSpecialKey,
        ctrl: Boolean = false,
        alt: Boolean = false,
    ): ByteArray {
        val csiModifier = when {
            ctrl && alt -> 7
            ctrl -> 5
            alt -> 3
            else -> 0
        }
        return when (key) {
            TerminalSpecialKey.ESC -> byteArrayOf(ESC_BYTE)
            TerminalSpecialKey.TAB -> if (alt) byteArrayOf(ESC_BYTE, TAB_BYTE) else byteArrayOf(TAB_BYTE)
            TerminalSpecialKey.ENTER -> if (alt) byteArrayOf(ESC_BYTE, ENTER_BYTE) else byteArrayOf(ENTER_BYTE)
            TerminalSpecialKey.BACKSPACE -> when {
                ctrl && alt -> byteArrayOf(ESC_BYTE, 0x08)
                ctrl -> byteArrayOf(0x08)
                alt -> byteArrayOf(ESC_BYTE, BACKSPACE_BYTE)
                else -> byteArrayOf(BACKSPACE_BYTE)
            }
            TerminalSpecialKey.UP -> encodeCsiCursorKey('A', csiModifier)
            TerminalSpecialKey.DOWN -> encodeCsiCursorKey('B', csiModifier)
            TerminalSpecialKey.RIGHT -> encodeCsiCursorKey('C', csiModifier)
            TerminalSpecialKey.LEFT -> encodeCsiCursorKey('D', csiModifier)
            TerminalSpecialKey.HOME -> encodeCsiCursorKey('H', csiModifier)
            TerminalSpecialKey.END -> encodeCsiCursorKey('F', csiModifier)
            TerminalSpecialKey.DELETE -> encodeCsiTildeKey(3, csiModifier)
            TerminalSpecialKey.PAGE_UP -> encodeCsiTildeKey(5, csiModifier)
            TerminalSpecialKey.PAGE_DOWN -> encodeCsiTildeKey(6, csiModifier)
        }
    }

    fun encodeChar(
        ch: Char,
        ctrl: Boolean = false,
        alt: Boolean = false,
    ): ByteArray {
        val base = when {
            ctrl -> encodeCtrlChar(ch)
            ch == '\n' -> byteArrayOf(ENTER_BYTE)
            else -> ch.toString().toByteArray(StandardCharsets.UTF_8)
        }
        return if (alt) {
            ByteArray(base.size + 1).also { out ->
                out[0] = ESC_BYTE
                base.copyInto(out, destinationOffset = 1)
            }
        } else {
            base
        }
    }

    fun encodeText(
        text: String,
        ctrl: Boolean = false,
        alt: Boolean = false,
    ): ByteArray {
        if (text.isEmpty()) return ByteArray(0)
        if (!ctrl && !alt) {
            val normalized = if (text.contains('\n')) text.replace('\n', '\r') else text
            return normalized.toByteArray(StandardCharsets.UTF_8)
        }
        val firstBytes = encodeChar(text[0], ctrl = ctrl, alt = alt)
        if (text.length == 1) return firstBytes
        val rest = text.substring(1).replace('\n', '\r').toByteArray(StandardCharsets.UTF_8)
        return firstBytes + rest
    }

    private fun encodeCtrlChar(ch: Char): ByteArray {
        val code = when (ch) {
            in 'a'..'z' -> ch.code - 'a'.code + 1
            in 'A'..'Z' -> ch.code - 'A'.code + 1
            '@', ' ' -> 0x00
            '[' -> 0x1B
            '\\' -> 0x1C
            ']' -> 0x1D
            '^' -> 0x1E
            '_' -> 0x1F
            '?' -> 0x7F
            else -> return ch.toString().toByteArray(StandardCharsets.UTF_8)
        }
        return byteArrayOf(code.toByte())
    }

    private fun encodeCsiCursorKey(finalChar: Char, modifier: Int): ByteArray {
        val seq = if (modifier == 0) {
            "\u001B[$finalChar"
        } else {
            "\u001B[1;$modifier$finalChar"
        }
        return seq.toByteArray(StandardCharsets.US_ASCII)
    }

    private fun encodeCsiTildeKey(code: Int, modifier: Int): ByteArray {
        val seq = if (modifier == 0) {
            "\u001B[${code}~"
        } else {
            "\u001B[$code;${modifier}~"
        }
        return seq.toByteArray(StandardCharsets.US_ASCII)
    }
}

/**
 * One-shot sticky modifier state machine for the virtual extra keys bar.
 * Arming CTRL or ALT applies to the next emitted key/character and then automatically resets.
 */
class OneShotModifierState {
    private val lock = Any()
    private var ctrlArmed: Boolean = false
    private var altArmed: Boolean = false

    fun snapshot(): ModifierSnapshot = synchronized(lock) {
        ModifierSnapshot(ctrlArmed = ctrlArmed, altArmed = altArmed)
    }

    fun toggleCtrl(): ModifierSnapshot = synchronized(lock) {
        ctrlArmed = !ctrlArmed
        ModifierSnapshot(ctrlArmed = ctrlArmed, altArmed = altArmed)
    }

    fun toggleAlt(): ModifierSnapshot = synchronized(lock) {
        altArmed = !altArmed
        ModifierSnapshot(ctrlArmed = ctrlArmed, altArmed = altArmed)
    }

    fun reset(): ModifierSnapshot = synchronized(lock) {
        ctrlArmed = false
        altArmed = false
        ModifierSnapshot(ctrlArmed = false, altArmed = false)
    }

    fun consumeForChar(
        ch: Char,
        physicalCtrl: Boolean = false,
        physicalAlt: Boolean = false,
    ): ByteArray {
        val (effCtrl, effAlt) = consumeModifiers(physicalCtrl, physicalAlt)
        return TerminalKeyEncoder.encodeChar(ch, ctrl = effCtrl, alt = effAlt)
    }

    fun consumeForText(
        text: String,
        physicalCtrl: Boolean = false,
        physicalAlt: Boolean = false,
    ): ByteArray {
        if (text.isEmpty()) return ByteArray(0)
        val (effCtrl, effAlt) = consumeModifiers(physicalCtrl, physicalAlt)
        return TerminalKeyEncoder.encodeText(text, ctrl = effCtrl, alt = effAlt)
    }

    fun consumeForSpecialKey(
        key: TerminalSpecialKey,
        physicalCtrl: Boolean = false,
        physicalAlt: Boolean = false,
    ): ByteArray {
        val (effCtrl, effAlt) = consumeModifiers(physicalCtrl, physicalAlt)
        return TerminalKeyEncoder.encodeSpecialKey(key, ctrl = effCtrl, alt = effAlt)
    }

    private fun consumeModifiers(physicalCtrl: Boolean, physicalAlt: Boolean): Pair<Boolean, Boolean> =
        synchronized(lock) {
            val effCtrl = ctrlArmed || physicalCtrl
            val effAlt = altArmed || physicalAlt
            ctrlArmed = false
            altArmed = false
            effCtrl to effAlt
        }
}
