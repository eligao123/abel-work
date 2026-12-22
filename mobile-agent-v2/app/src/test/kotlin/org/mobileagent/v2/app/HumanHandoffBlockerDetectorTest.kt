package org.mobileagent.v2.app

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.mobileagent.v2.app.HumanHandoffBlockerDetector.Type
import org.mobileagent.v2.spi.ExecutionMode
import org.mobileagent.v2.spi.ObservedSurface
import org.mobileagent.v2.spi.PrunedNode
import org.mobileagent.v2.spi.RectPx
import org.mobileagent.v2.spi.WindowSecurityState

class HumanHandoffBlockerDetectorTest {
    @Test
    fun recognizesSystemComponentsAndCompactPermissionDialog() {
        assertEquals(Type.SYSTEM_PERMISSION, HumanHandoffBlockerDetector.detect(handoffSurface("com.android.permissioncontroller")))
        assertEquals(Type.SYSTEM_PERMISSION, HumanHandoffBlockerDetector.detect(handoffSurface("com.vendor.packageinstaller")))
        val dialog = handoffSurface(
            nodes = listOf(
                handoffNode("request", "是否允许访问相机？"),
                handoffNode("allow", description = "仅在使用期间允许", clickable = true),
                handoffNode("deny", "不允许", clickable = true),
            ),
        )
        assertEquals(Type.SYSTEM_PERMISSION, HumanHandoffBlockerDetector.detect(dialog))
        assertNull(HumanHandoffBlockerDetector.detect(dialog.copy(nodes = dialog.nodes.dropLast(1))))
        assertNull(HumanHandoffBlockerDetector.detect(dialog.copy(nodes = dialog.nodes.map { it.copy(clickable = false) })))
    }

    @ParameterizedTest
    @ValueSource(strings = ["滑块验证", "拖动下方滑块", "向右滑动", "人机验证", "图形验证码", "请按顺序点击"])
    fun recognizesVisibleVerificationPrompts(prompt: String) {
        val node = handoffNode("notice", description = prompt)
        val surface = handoffSurface(nodes = emptyList()).copy(localRiskNodes = listOf(node))
        assertEquals(Type.CAPTCHA_VERIFICATION, HumanHandoffBlockerDetector.detect(surface))
        assertNull(HumanHandoffBlockerDetector.detect(surface.copy(localRiskNodes = listOf(
            node.copy(bounds = RectPx(10, 300, 20, 320)),
        ))))
    }

    @Test
    fun recognizesOneTapAndPhoneCodeLoginForms() {
        val oneTap = handoffSurface(nodes = listOf(handoffNode("one-tap", "本机号码一键登录", clickable = true)))
        val phoneCode = handoffSurface(nodes = listOf(
            handoffNode("phone", editable = true, description = "请输入手机号"),
            handoffNode("code", editable = true, description = "短信验证码"),
            handoffNode("login", "登录", clickable = true),
        ))
        val codeRequest = handoffSurface(nodes = listOf(
            handoffNode("title", "短信验证码登录"),
            handoffNode("get-code", "获取验证码", clickable = true),
        ))
        for (page in listOf(oneTap, phoneCode, codeRequest)) {
            assertEquals(Type.LOGIN_WALL, HumanHandoffBlockerDetector.detect(page))
        }
    }

    @Test
    fun shortNoticesContainOnlyChineseAndPunctuation() {
        for (type in Type.entries) {
            assertTrue(type.message.length in 1..20)
            assertTrue(type.message.matches(Regex("[\\p{IsHan}，。！？]+")))
            assertTrue(type.reasonCode.matches(Regex("[A-Z_]+")))
        }
    }

    @Test
    fun ignoresBrowsingCartAndSearchSurfacesWithLoginLinks() {
        val login = handoffNode("login", "登录", clickable = true)
        val product = handoffNode("product", "纸巾组合装", clickable = true)
        val oneTap = login.copy(text = "微信一键登录")
        val search = handoffNode("search", description = "搜索商品", editable = true)
        for (nodes in listOf(
            listOf(login),
            listOf(handoffNode("heading", "首页"), login, product),
            listOf(handoffNode("heading", "商品列表"), oneTap, product, handoffNode("carousel", "向右滑动")),
            listOf(handoffNode("heading", "搜索结果"), oneTap, search, product),
            listOf(handoffNode("heading", "购物车"), oneTap, product),
            listOf(handoffNode("heading", "购物车(2)"), oneTap, product),
        )) assertNull(HumanHandoffBlockerDetector.detect(handoffSurface(nodes = nodes)))
    }

    @ParameterizedTest
    @ValueSource(strings = ["立即支付", "确认付款", "提交订单", "免密支付", "收银台", "微信支付", "指纹验证"])
    fun checkoutAndBiometricFlowsTakePrecedenceEvenOverCaptcha(mark: String) {
        val surface = handoffSurface(nodes = listOf(handoffNode("challenge", "安全验证"))).copy(
            localRiskNodes = listOf(handoffNode("payment", mark, clickable = true)),
        )
        assertNull(HumanHandoffBlockerDetector.detect(surface))
    }

    @ParameterizedTest
    @ValueSource(strings = ["Pay Now", "Place Order", "今すぐ支払う", "결제하기", "Pagar ahora", "Confirmer le paiement", "Jetzt bezahlen", "Оплатить", "ادفع الآن", "Finalizar pedido"])
    fun localizedCheckoutStaysInThePaymentFlow(mark: String) {
        val page = handoffSurface(nodes = listOf(handoffNode("challenge", "安全验证"))).copy(
            localRiskNodes = listOf(handoffNode("payment", mark, clickable = true)),
        )
        assertNull(HumanHandoffBlockerDetector.detect(page))
        assertTrue(PaymentAuthSurfaceDetector.isPaymentFlowSurface(page))
    }

    @Test
    fun detectsLocalizedPermissionCaptchaAndStrongLogin() {
        for ((allow, deny) in listOf("今回のみ" to "許可しない", "허용" to "허용 안 함", "Permitir" to "No permitir",
            "Autoriser" to "Refuser", "Zulassen" to "Nicht zulassen")) {
            val page = handoffSurface(nodes = listOf(handoffNode("allow", allow, clickable = true),
                handoffNode("deny", deny, clickable = true)))
            assertEquals(Type.SYSTEM_PERMISSION, HumanHandoffBlockerDetector.detect(page))
        }
        for (mark in listOf("画像認証", "보안 확인", "No soy un robot", "Vérification de sécurité", "Sicherheitsprüfung")) {
            assertEquals(Type.CAPTCHA_VERIFICATION,
                HumanHandoffBlockerDetector.detect(handoffSurface(nodes = listOf(handoffNode("challenge", mark)))))
        }
        for ((field, button) in listOf("パスワード" to "ログイン", "비밀번호" to "로그인", "Contraseña" to "Iniciar sesión",
            "Mot de passe" to "Se connecter", "Passwort" to "Anmelden")) {
            assertTrue(HumanHandoffBlockerDetector.isCredentialField(field))
            val nodes = listOf(handoffNode("password", field, editable = true), handoffNode("login", button, clickable = true))
            assertEquals(Type.LOGIN_WALL, HumanHandoffBlockerDetector.detect(handoffSurface(nodes = nodes)))
        }
    }

    @Test
    fun keepsProtectedAndIncompleteLoginSurfacesInExistingSafetyFlow() {
        val page = handoffSurface(nodes = listOf(handoffNode("login", "微信一键登录", clickable = true)))
        assertNull(HumanHandoffBlockerDetector.detect(page.copy(windowSecurityState = WindowSecurityState.SUSPECTED_PROTECTED)))
        assertNull(HumanHandoffBlockerDetector.detect(page.copy(coverageIncomplete = true)))
    }

    @Test
    fun explicitlyIdentifiedCredentialFieldsRequireManualInput() {
        assertTrue(HumanHandoffBlockerDetector.isCredentialField("输入短信验证码", null))
        assertTrue(HumanHandoffBlockerDetector.isCredentialField("loginSmsCode"))
        assertTrue(HumanHandoffBlockerDetector.isCredentialField("密碼"))
        assertFalse(HumanHandoffBlockerDetector.isCredentialField("搜索商品", "product_search_input"))
        assertFalse(HumanHandoffBlockerDetector.isCredentialField("手机号"))
    }
}

internal fun handoffSurface(
    pkg: String = "shop.example",
    nodes: List<PrunedNode> = listOf(handoffNode("plain", "普通页面")),
    id: String = "capture",
): ObservedSurface = ObservedSurface(
    captureId = id,
    monotonicNanos = 100L,
    mode = ExecutionMode.MODE_1_ACCESSIBILITY,
    packageName = pkg,
    viewportWidthPx = 200,
    viewportHeightPx = 200,
    isSecureFlagSuspected = false,
    nodes = nodes,
    surfaceFingerprint = id,
)

internal fun handoffNode(
    id: String,
    text: String? = null,
    description: String? = null,
    clickable: Boolean = false,
    editable: Boolean = false,
): PrunedNode = PrunedNode(
    nodeId = id, text = text, contentDescription = description, bounds = RectPx(10, 10, 40, 40),
    clickable = clickable, editable = editable,
)
