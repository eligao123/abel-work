package org.mobileagent.v2.app.tool.approval.voice

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class ApprovalVoiceTextTest {
    @Test
    fun matchesOnlyExplicitDecimalFormsAndKnownMetadata() {
        val first = challenge(12_345)
        for (text in listOf(
            "012345", "０１２３４５", "零一二三四五", "〇幺两三四五",
            " ０ 幺\t２ 三 四 五。 ", "<|zh|><|NEUTRAL|><|Speech|><|woitn|> 〇一二三四五!",
        )) {
            assertTrue(ApprovalVoiceText.matches(first, text))
        }
        assertTrue(ApprovalVoiceText.matches(challenge(678_906), "六七八九零六？"))
    }

    @Test
    fun rejectsHomophonesExtraTextWrongOrderAndRepeatedReading() {
        val challenge = challenge(12_345)
        for (text in listOf(
            "", "01234", "102345", "012346", "0123456", "012345012345", "012345 012345",
            "洞一二三四五", "零衣二三四五", "零一而三四五", "零一十七四五", "零一百三四五",
            "零一千三四五", "口令012345", "012345确认", "012,345", "012.345", "012345。。",
            "012345.6", "012345-", "①②③④⑤⑥", "٠١٢٣٤٥", "012\u200B345", " ".repeat(256) + "012345",
        )) {
            assertFalse(ApprovalVoiceText.matches(challenge, text))
        }
    }

    @Test
    fun rejectsUnknownMalformedAndEmbeddedControlTags() {
        val challenge = challenge(12_345)
        for (text in listOf(
            "<|custom|>012345", "<|zh012345", "<|zh|><|unknown|>012345",
            "01<|zh|>2345", "012345<|zh|>", "<|zh|>", "<|ZH|>012345", "<|nospeech|>012345",
        )) {
            assertFalse(ApprovalVoiceText.matches(challenge, text))
        }
    }

    @Test
    fun enrollmentIgnoresFormattingButStillRequiresTheWholePhrase() {
        val prompt = "请读 Mars，第一句。"
        for (text in listOf(
            "请读 Mars 第一句", "请读　ＭＡＲＳ，第一句.", "请 读 mars, 第 一 句！。",
            "<|zh|><|NEUTRAL|><|Speech|>\t请读 Mars 第一句 !", "\u00a0请读 MArS 第一句。\n",
        )) {
            assertTrue(VoiceEnrollmentText.matches(prompt, text))
        }
        for (text in listOf(
            "无关口令。", "请读 Mars 第二句", "请读 Mars", "请读 Mars 第一句请读 Mars 第一句",
            "前缀请读 Mars 第一句", "请读 M\u200bars 第一句", "<|unknown|>请读 Mars 第一句", "。！ ",
        )) {
            assertFalse(VoiceEnrollmentText.matches(prompt, text))
        }
        assertFalse(VoiceEnrollmentText.matches("。", "  !"))
    }

    private fun challenge(code: Int): ApprovalVoiceChallenge {
        val generator = ApprovalVoiceChallengeGenerator(ScriptedApprovalVoiceRandom(code), RecentApprovalVoiceCodes())
        return requireNotNull(generator.issue(generator.newRequestId(), TEST_VOICE_PAYLOAD_SHA256, Any(), 1L, 0, 0L, 1L))
    }
}
