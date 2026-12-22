package org.mobileagent.v2.app

import java.util.Locale
import org.mobileagent.v2.app.MarsLocalizedCopy.Line
import org.mobileagent.v2.kernel.FinancialActionRisk
import org.mobileagent.v2.spi.ExecutionMode
import org.mobileagent.v2.spi.ObservedSurface
import org.mobileagent.v2.spi.PrunedNode
import org.mobileagent.v2.spi.WindowSecurityState

internal object HumanHandoffBlockerDetector {
    enum class Type(private val line: Line, val reasonCode: String) {
        SYSTEM_PERMISSION(Line.PERMISSION, "PERMISSION_DIALOG"),
        CAPTCHA_VERIFICATION(Line.CAPTCHA, "CAPTCHA_CHALLENGE"),
        LOGIN_WALL(Line.LOGIN, "LOGIN_REQUIRED");

        val message get() = message(Locale.CHINA)
        fun message(locale: Locale, tone: ControlTone = ControlTone.WARM) = MarsLocalizedCopy.handoff(line, locale, tone)
    }

    fun detect(surface: ObservedSurface): Type? {
        if (surface.mode != ExecutionMode.MODE_1_ACCESSIBILITY ||
            surface.effectiveWindowSecurityState == WindowSecurityState.SUSPECTED_PROTECTED
        ) return null

        val visible = (surface.nodes.asSequence() + surface.localRiskNodes.asSequence())
            .filter { node ->
                val bounds = node.bounds
                bounds.width > 0 && bounds.height > 0 && bounds.right > 0 && bounds.bottom > 0 &&
                    bounds.left < surface.viewportWidthPx && bounds.top < surface.viewportHeightPx
            }.toList()
        val labeled = visible.mapNotNull { node ->
            val labels = listOfNotNull(node.text, node.contentDescription).map(::normalize).filter(String::isNotEmpty)
            labels.takeIf { it.isNotEmpty() }?.let { LabeledNode(node, it) }
        }
        val pageLabels = labeled.filterNot { it.node.editable }.flatMap { it.labels }
        if (CHECKOUT.containsMatchIn(surface.activityHint.orEmpty()) ||
            MultilingualSafetyTerms.checkout.containsMatchIn(normalize(surface.activityHint.orEmpty())) ||
            pageLabels.any {
                DeceptiveBillingGuard.isCheckoutLabel(it) || CHECKOUT.containsMatchIn(it) || FinancialActionRisk.requiresApproval(it) ||
                    MultilingualSafetyTerms.checkout.containsMatchIn(it)
            }
        ) return null

        if (isPermissionWindowPackage(surface.packageName)) return Type.SYSTEM_PERMISSION
        val buttons = labeled.filter { it.isButton }
        val browsing = pageLabels.any(BROWSING::containsMatchIn) ||
            (visible.any { it.scrollable } && buttons.size > MAX_LOGIN_CONTROLS)
        if (labeled.size <= MAX_PERMISSION_DIALOG_LABEL_NODES && visible.none { it.editable || it.scrollable } &&
            !browsing &&
            buttons.any { allow -> allow.labels.any(ALLOW_PERMISSION::matches) &&
                buttons.any { deny -> deny !== allow && deny.labels.any(DENY_PERMISSION::matches) }
            }
        ) return Type.SYSTEM_PERMISSION

        if (pageLabels.any(CAPTCHA_PROMPT::containsMatchIn) || (!browsing && pageLabels.any(CAPTCHA_TITLE::matches))) {
            return Type.CAPTCHA_VERIFICATION
        }
        if (surface.coverageIncomplete || browsing) return null

        val hasLoginField = labeled.any { it.node.editable && it.labels.any { label -> LOGIN_FIELD.containsMatchIn(label) || isCredentialField(label) } } ||
            visible.any { it.editable && it.sensitive }
        val hasLoginSubmit = buttons.any { it.labels.any(LOGIN_SUBMIT::matches) }
        val hasPrimaryAction = buttons.any { it.labels.any(LOGIN_PRIMARY_ACTION::matches) }
        val hasCodeRequest = buttons.any { it.labels.any(CODE_REQUEST::matches) }
        if (hasPrimaryAction || (hasLoginField && (hasLoginSubmit || hasCodeRequest)) ||
            (hasCodeRequest && (hasLoginSubmit || pageLabels.any(LOGIN_TITLE::matches)))
        ) return Type.LOGIN_WALL
        return null
    }

    fun isPermissionWindowPackage(packageName: String): Boolean =
        packageName.lowercase(Locale.ROOT).split('.').any { it == "permissioncontroller" || it == "packageinstaller" }

    fun isCredentialField(vararg labels: String?): Boolean =
        labels.filterNotNull().map(::normalize).any {
            CREDENTIAL_FIELD.containsMatchIn(it) || MultilingualSafetyTerms.credential.containsMatchIn(it)
        }

    private data class LabeledNode(val node: PrunedNode, val labels: List<String>) {
        val isButton get() = node.enabled && !node.editable &&
            (node.clickable || node.semanticRole == "button" || node.className?.endsWith("Button") == true)
    }

    private fun normalize(label: String): String = MultilingualSafetyTerms.normalize(label).lowercase(Locale.ROOT)

    private const val MAX_PERMISSION_DIALOG_LABEL_NODES = 12
    private const val MAX_LOGIN_CONTROLS = 8
    private val CHECKOUT = Regex(
        "收银台|(?:应付|实付)(?:金额|\\s*[:：¥￥])|付款金额|支付金额|待支付|选择支付方式|确认订单|确认下单|去结算|结算页|" +
            "支付密码|交易密码|支付验证码|交易验证码|免密支付|微信支付|支付宝(?:支付|付款)|" +
            "(?:指纹|面容|刷脸|人脸)(?:验证|支付|付款)|生物识别|cashier|checkout|paymentauth|payconfirm|" +
            "payment (?:pin|password|verification)|fingerprint|biometric|face id",
        RegexOption.IGNORE_CASE,
    )
    private val CAPTCHA_PROMPT = Regex(
        "拖动.{0,6}滑块|按住滑块|按顺序点击|verify you are human|slide to verify|drag the slider|" +
            "ロボットではない|スライダーを(?:動か|ドラッグ)|로봇이 아닙니다|슬라이더를|verifica que eres human[oa]|no soy un robot|" +
            "vous êtes humain|je ne suis pas un robot|kein roboter|bestätigen sie, dass sie ein mensch sind|" +
            "não sou um robô|confirme que você é humano|я не робот|подтвердите, что вы человек|لست روبوت",
    )
    private val CAPTCHA_TITLE = Regex(
        "(?:请(?:完成)?)?(?:滑[块动]验证|向右滑动|安全验证|人机验证|拼图验证|图形验证码|点选验证|" +
            "captcha|recaptcha|hcaptcha|human verification|画像認証|セキュリティ確認|보안 확인|보안 인증|verificaci[oó]n de seguridad|" +
            "v[ée]rification de s[ée]curit[ée]|sicherheitspr[üu]fung|verifica[çc][aã]o de seguran[çc]a|" +
            "проверка безопасности|التحقق الأمني)[。！!]?",
    )
    private val ALLOW_PERMISSION = Regex(
        "允许|允许一次|始终允许|仅此次允许|仅在(?:使用中|使用期间|使用该应用时)允许|allow|allow only while using the app|" +
            "while using the app|only this time|always allow|" +
            "許可|今回のみ|アプリの使用時のみ|허용|이번만 허용|앱 사용 중에만 허용|permitir|solo esta vez|mientras se usa la aplicación|" +
            "autoriser|cette fois seulement|lors de l’utilisation de l’application|zulassen|nur dieses mal|bei nutzung der app|" +
            "permitir durante o uso do app|somente desta vez|разрешить|только в этот раз|при использовании приложения|سماح|السماح|هذه المرة فقط",
    )
    private val DENY_PERMISSION = Regex(
        "拒绝|禁止|不允许|不再询问|deny|don['’]t allow|許可しない|拒否|허용 안 함|허용하지 않음|" +
            "no permitir|denegar|refuser|ne pas autoriser|nicht zulassen|ablehnen|não permitir|negar|" +
            "не разрешать|отклонить|عدم السماح|رفض",
    )
    private val BROWSING = Regex(
        "搜索结果|商品列表|商家列表|全部商品|加入购物车|商品分类|暂无商品|^购物车$|购物车为空|购物车\\s*[(（]\\d+|" +
            "商品详情|购物车.*结算|search results|add to cart|cart is empty|" +
            "検索結果|カートに入れる|검색 결과|장바구니에 담기|resultados de búsqueda|añadir al carrito|" +
            "résultats de recherche|ajouter au panier|suchergebnisse|in den warenkorb|resultados da pesquisa|" +
            "adicionar ao carrinho|результаты поиска|в корзину|نتائج البحث|أضف إلى السلة",
    )
    private val LOGIN_FIELD = Regex(
        "手机号|手机号码|密码|验证码|账号|phone number|mobile number|password|verification code|one-time code|" +
            "電話番号|ユーザー名|전화번호|사용자 이름|número de teléfono|nombre de usuario|numéro de téléphone|nom d’utilisateur|" +
            "telefonnummer|benutzername|número de telefone|nome de usuário|номер телефона|имя пользователя|رقم الهاتف|اسم المستخدم",
    )
    private const val LOCAL_LOGIN =
        "ログイン|サインイン|로그인|iniciar sesión|acceder|se connecter|connexion|anmelden|einloggen|" +
            "entrar|iniciar sessão|войти|вход|تسجيل الدخول"
    private val LOGIN_TITLE = Regex("(?:手机号码?|短信验证码|账号密码|账号)?登录|登录验证|(?:sign|log) in|$LOCAL_LOGIN")
    private val LOGIN_SUBMIT = Regex("登录|立即登录|确认登录|登录/注册|登[入錄]|log in|sign in|$LOCAL_LOGIN")
    private val LOGIN_PRIMARY_ACTION = Regex(
        "(?:本机(?:号码|手机号)?|微信|支付宝|手机号)?一键登录|(?:切换|使用)?(?:短信验证码|账号密码)登录|" +
            "(?:使用)?本机号码登录|(?:sign in|log in) with (?:sms|phone number)|" +
            "電話番号でログイン|휴대전화 번호로 로그인|iniciar sesión con (?:sms|el teléfono)|se connecter par sms|" +
            "mit telefonnummer anmelden|entrar com número de telefone|войти по номеру телефона|تسجيل الدخول برقم الهاتف",
    )
    private val CODE_REQUEST = Regex(
        "(?:获取|发送|重新发送)(?:短信)?验证码|(?:get|send) (?:verification )?code|コードを送信|인증번호 받기|인증번호 전송|" +
            "enviar c[oó]digo|obtener c[oó]digo|envoyer le code|recevoir un code|code (?:senden|anfordern)|" +
            "enviar c[oó]digo|receber c[oó]digo|получить код|отправить код|إرسال الرمز",
    )
    private val CREDENTIAL_FIELD = Regex(
        "密[码碼]|[验驗][证證][码碼]|password|passcode|(?:sms|verif(?:y|ication)|one[ _-]?time)[ _-]?code|" +
            "(?<![a-z])(?:otp|pin)(?:[ _-]?(?:code|input|field))?(?![a-z])",
    )
}
