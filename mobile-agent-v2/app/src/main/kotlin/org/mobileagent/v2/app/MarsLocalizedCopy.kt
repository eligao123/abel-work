package org.mobileagent.v2.app

import java.util.Locale

/** Short deterministic text for speech and status surfaces. Codes are kept at the caller. */
object MarsLocalizedCopy {
    enum class Line {
        PAYMENT, NON_PUBLIC_IP, PERMISSION, CAPTCHA, LOGIN, HANDOFF_LIMIT, TASK_ENDED, EMERGENCY_STOP,
        APP_OPENED, DEALS, CART, REVIEW, SEARCHING, WORKING,
        REPEAT, RETRY_CHOICE, CHOOSE_ON_SCREEN, CHECK_SCREEN, START, NETWORK, SCREEN_BUSY, CHANNEL_UNAVAILABLE,
        READ_SCREEN, DONE, CANCELLED, PAUSED, RESTATE_REQUEST,
    }

    private data class Copy(
        val lines: List<String>,
        val singleChoice: (String) -> String,
        val alternative: (String, String) -> String,
        val separator: String = ", ",
    ) {
        init {
            require(lines.size == Line.entries.size)
        }
    }

    fun text(line: Line, locale: Locale): String = copy(locale).lines[line.ordinal]

    fun choices(options: List<String>, locale: Locale): String {
        if (options.isEmpty()) return ""
        val copy = copy(locale)
        return if (options.size == 1) copy.singleChoice(options.single())
        else copy.alternative(options.dropLast(1).joinToString(copy.separator), options.last())
    }

    internal fun isMilestone(text: String): Boolean = milestoneLines.contains(text)

    private fun copy(locale: Locale): Copy = packs[when (locale.language) {
        "cmn", "yue" -> "zh"
        else -> locale.language
    }] ?: packs.getValue("en")

    private val packs = mapOf(
        "zh" to Copy(listOf(
            "涉及付款操作，需要你确认一下才能继续", "当前网络拦截了网页查询，若使用代理，可切换直连后重试。",
            "请处理权限弹窗，再点继续", "请手动完成安全验证，再点继续", "请手动登录，再点继续",
            "多次受阻，任务已结束", "任务已结束", "急停已触发，任务已结束",
            "已打开应用", "正在看优惠", "正在加购", "正在核对订单", "正在选品比价", "还在处理，稍等",
            "没听清，再说一遍？", "没听清，你想选哪个？", "你在屏幕上点一下吧", "这步卡住了，你看下屏幕",
            "好，开始处理", "网络有点慢，稍后再试", "屏幕忙，请稍后再试", "控机未就绪，请稍后再试",
            "详细内容请看屏幕", "任务已完成", "任务已取消", "任务已暂停，请看屏幕",
            "请用一句话重说完整需求。",
        ), { "按" + it + "来吗？" }, { first, last -> first + "还是" + last + "？" }, "、"),
        "en" to Copy(listOf(
            "Please confirm the payment to continue.", "Your network blocked the request. If you use a proxy, try connecting directly.",
            "Handle the permission prompt, then tap Continue.", "Complete the security check, then tap Continue.", "Sign in, then tap Continue.",
            "The task ended after several interruptions.", "The task has ended.", "Emergency stop activated. The task has ended.",
            "The app is open.", "Checking deals.", "Adding to cart.", "Reviewing the order.", "Comparing options.", "Still working on it.",
            "Could you say that again?", "Which one did you mean?", "Please choose on the screen.", "I'm stuck here. Check the screen.",
            "Okay, I'll get started.", "The connection is slow. Try again shortly.", "The screen is busy. Try again shortly.",
            "Device control is unavailable. Try again shortly.", "See the screen for details.", "The task is complete.", "The task was cancelled.",
            "The task is paused. Check the screen.",
            "Please repeat your full request in one sentence.",
        ), { "Go with $it?" }, { first, last -> "$first or $last?" }),
        "ja" to Copy(listOf(
            "続けるには、お支払いを確認してください。", "ネットワークで遮断されました。プロキシを使っている場合は、直接接続でお試しください。",
            "権限の確認を済ませてから「続行」を押してください。", "認証を済ませてから「続行」を押してください。", "ログインしてから「続行」を押してください。",
            "何度か中断したため、タスクを終了しました。", "タスクを終了しました。", "緊急停止でタスクを終了しました。",
            "アプリを開きました。", "お得な情報を確認中です。", "カートに追加中です。", "注文内容を確認中です。", "候補を比較中です。", "もう少しお待ちください。",
            "もう一度お願いします。", "どれにしますか？", "画面で選んでください。", "画面をご確認ください。",
            "はい、始めます。", "接続が遅いようです。後でもう一度お試しください。", "画面が使用中です。後でもう一度お試しください。",
            "端末を操作できません。後でもう一度お試しください。", "詳しくは画面をご覧ください。", "完了しました。", "キャンセルしました。", "一時停止しました。画面をご確認ください。",
            "ご用件を一言でどうぞ。",
        ), { it + "にしますか？" }, { first, last -> first + "と" + last + "、どちらにしますか？" }, "、"),
        "ko" to Copy(listOf(
            "계속하려면 결제를 확인해 주세요.", "네트워크에서 요청이 차단됐어요. 프록시를 사용 중이라면 직접 연결해 보세요.",
            "권한 요청을 처리한 뒤 계속을 눌러 주세요.", "보안 확인을 마치고 계속을 눌러 주세요.", "로그인한 뒤 계속을 눌러 주세요.",
            "여러 번 중단되어 작업을 끝냈어요.", "작업이 종료됐어요.", "긴급 정지로 작업이 종료됐어요.",
            "앱을 열었어요.", "할인을 확인 중이에요.", "장바구니에 담고 있어요.", "주문을 확인 중이에요.", "상품을 비교 중이에요.", "아직 처리 중이에요.",
            "다시 말씀해 주실래요?", "어느 쪽을 말씀하셨나요?", "화면에서 골라 주세요.", "잠시 막혔어요. 화면을 봐 주세요.",
            "네, 시작할게요.", "연결이 느려요. 잠시 후 다시 시도해 주세요.", "화면이 사용 중이에요. 잠시 후 다시 시도해 주세요.",
            "지금은 기기를 조작할 수 없어요.", "자세한 내용은 화면을 확인해 주세요.", "작업을 마쳤어요.", "작업을 취소했어요.", "잠시 멈췄어요. 화면을 봐 주세요.",
            "전체 요청을 한 문장으로 다시 말씀해 주세요.",
        ), { "$it 선택할까요?" }, { first, last -> "$first, $last 중 어느 쪽이 좋으세요?" }),
        "es" to Copy(listOf(
            "Confirma el pago para continuar.", "Tu red bloqueó la consulta. Si usas un proxy, prueba con una conexión directa.",
            "Responde al aviso de permisos y toca Continuar.", "Completa la verificación y toca Continuar.", "Inicia sesión y toca Continuar.",
            "La tarea terminó tras varias interrupciones.", "La tarea ha terminado.", "Se activó la parada de emergencia. La tarea terminó.",
            "La aplicación está abierta.", "Estoy buscando ofertas.", "Añadiendo al carrito.", "Revisando el pedido.", "Comparando opciones.", "Sigo trabajando en ello.",
            "¿Puedes repetirlo?", "¿Cuál querías elegir?", "Elige en la pantalla.", "No puedo continuar. Mira la pantalla.",
            "Vale, empiezo.", "La conexión va lenta. Inténtalo en un momento.", "La pantalla está ocupada. Inténtalo en un momento.",
            "El control del dispositivo no está disponible.", "Mira la pantalla para ver los detalles.", "Tarea completada.", "Tarea cancelada.", "La tarea está en pausa. Mira la pantalla.",
            "Repite tu solicitud completa en una frase.",
        ), { "¿Te parece bien $it?" }, { first, last -> "¿$first o $last?" }),
        "fr" to Copy(listOf(
            "Confirmez le paiement pour continuer.", "Votre réseau a bloqué la requête. Si vous utilisez un proxy, essayez une connexion directe.",
            "Répondez à la demande d’autorisation, puis touchez Continuer.", "Terminez la vérification, puis touchez Continuer.", "Connectez-vous, puis touchez Continuer.",
            "La tâche s’est arrêtée après plusieurs interruptions.", "La tâche est terminée.", "L’arrêt d’urgence a mis fin à la tâche.",
            "L’application est ouverte.", "Je vérifie les offres.", "Ajout au panier.", "Je vérifie la commande.", "Je compare les options.", "Je m’en occupe encore.",
            "Vous pouvez répéter ?", "Vous vouliez lequel ?", "Choisissez à l’écran.", "Je suis bloqué ici. Regardez l’écran.",
            "D’accord, je commence.", "La connexion est lente. Réessayez dans un instant.", "L’écran est occupé. Réessayez dans un instant.",
            "Le contrôle de l’appareil est indisponible.", "Les détails sont à l’écran.", "C’est terminé.", "La tâche a été annulée.", "La tâche est en pause. Regardez l’écran.",
            "Répétez votre demande complète en une phrase.",
        ), { "On choisit $it ?" }, { first, last -> "$first ou $last ?" }),
        "de" to Copy(listOf(
            "Bestätige die Zahlung, um fortzufahren.", "Dein Netzwerk hat die Anfrage blockiert. Falls du einen Proxy nutzt, versuche es direkt.",
            "Beantworte die Berechtigungsabfrage und tippe auf Weiter.", "Schließe die Sicherheitsprüfung ab und tippe auf Weiter.", "Melde dich an und tippe auf Weiter.",
            "Die Aufgabe wurde nach mehreren Unterbrechungen beendet.", "Die Aufgabe wurde beendet.", "Der Notstopp hat die Aufgabe beendet.",
            "Die App ist geöffnet.", "Ich prüfe die Angebote.", "Ich lege es in den Warenkorb.", "Ich prüfe die Bestellung.", "Ich vergleiche die Optionen.", "Ich bin noch dran.",
            "Kannst du das wiederholen?", "Welche Option meinst du?", "Wähle bitte auf dem Bildschirm.", "Ich komme hier nicht weiter. Schau auf den Bildschirm.",
            "Okay, ich lege los.", "Die Verbindung ist langsam. Versuche es gleich noch mal.", "Der Bildschirm ist belegt. Versuche es gleich noch mal.",
            "Die Gerätesteuerung ist gerade nicht verfügbar.", "Die Details stehen auf dem Bildschirm.", "Die Aufgabe ist erledigt.", "Die Aufgabe wurde abgebrochen.", "Die Aufgabe pausiert. Schau auf den Bildschirm.",
            "Wiederhole deine vollständige Anfrage bitte in einem Satz.",
        ), { "Soll ich $it nehmen?" }, { first, last -> "$first oder $last?" }),
        "ar" to Copy(listOf(
            "أكّد الدفع للمتابعة.", "حجبت الشبكة الطلب. إذا كنت تستخدم وسيطًا، فجرّب الاتصال المباشر.",
            "تعامل مع طلب الإذن ثم اضغط متابعة.", "أكمل التحقق ثم اضغط متابعة.", "سجّل الدخول ثم اضغط متابعة.",
            "انتهت المهمة بعد عدة مقاطعات.", "انتهت المهمة.", "أوقف زر الطوارئ المهمة.",
            "فُتح التطبيق.", "أبحث عن العروض.", "أضيفه إلى السلة.", "أراجع الطلب.", "أقارن الخيارات.", "ما زلت أعمل على ذلك.",
            "هل يمكنك أن تعيد ما قلت؟", "أي خيار تقصد؟", "اختر من الشاشة.", "توقفت هنا. انظر إلى الشاشة.",
            "حسنًا، سأبدأ.", "الاتصال بطيء. حاول مجددًا بعد قليل.", "الشاشة مشغولة. حاول مجددًا بعد قليل.",
            "التحكم بالجهاز غير متاح الآن.", "التفاصيل على الشاشة.", "اكتملت المهمة.", "أُلغيت المهمة.", "توقفت المهمة مؤقتًا. انظر إلى الشاشة.",
            "أعد طلبك كاملًا في جملة واحدة.",
        ), { "هل نختار $it؟" }, { first, last -> "$first أم $last؟" }, "، "),
        "ru" to Copy(listOf(
            "Подтвердите оплату, чтобы продолжить.", "Сеть заблокировала запрос. Если у вас включён прокси, попробуйте подключиться напрямую.",
            "Ответьте на запрос разрешения и нажмите «Продолжить».", "Пройдите проверку и нажмите «Продолжить».", "Войдите в аккаунт и нажмите «Продолжить».",
            "Задача завершилась после нескольких пауз.", "Задача завершена.", "Аварийная остановка завершила задачу.",
            "Приложение открыто.", "Проверяю скидки.", "Добавляю в корзину.", "Проверяю заказ.", "Сравниваю варианты.", "Ещё работаю над этим.",
            "Можете повторить?", "Какой вариант вы имели в виду?", "Выберите на экране.", "Дальше не получается. Посмотрите на экран.",
            "Хорошо, начинаю.", "Соединение медленное. Попробуйте чуть позже.", "Экран занят. Попробуйте чуть позже.",
            "Управление устройством сейчас недоступно.", "Подробности на экране.", "Задача выполнена.", "Задача отменена.", "Задача приостановлена. Посмотрите на экран.",
            "Повторите просьбу целиком одним предложением.",
        ), { "Выбрать $it?" }, { first, last -> "$first или $last?" }),
        "pt" to Copy(listOf(
            "Confirme o pagamento para continuar.", "Sua rede bloqueou a consulta. Se usa um proxy, tente se conectar diretamente.",
            "Responda ao pedido de permissão e toque em Continuar.", "Conclua a verificação e toque em Continuar.", "Entre na sua conta e toque em Continuar.",
            "A tarefa terminou após várias interrupções.", "A tarefa foi encerrada.", "A parada de emergência encerrou a tarefa.",
            "O app está aberto.", "Estou conferindo as ofertas.", "Adicionando ao carrinho.", "Conferindo o pedido.", "Comparando opções.", "Ainda estou cuidando disso.",
            "Pode repetir?", "Qual opção você quis dizer?", "Escolha na tela.", "Não consegui avançar. Veja a tela.",
            "Certo, vou começar.", "A conexão está lenta. Tente novamente em instantes.", "A tela está ocupada. Tente novamente em instantes.",
            "O controle do dispositivo está indisponível agora.", "Veja os detalhes na tela.", "Tarefa concluída.", "Tarefa cancelada.", "A tarefa está pausada. Veja a tela.",
            "Repita seu pedido completo em uma frase.",
        ), { "Vamos de $it?" }, { first, last -> "$first ou $last?" }),
    )

    internal fun milestone(line: Line, locale: Locale, tone: ControlTone): String {
        val index = line.ordinal - Line.APP_OPENED.ordinal
        val language = languageKey(locale)
        val options = compactMilestones[language] ?: compactMilestones.getValue("en")
        val variant = when (tone) {
            ControlTone.CONCISE -> 0
            ControlTone.WARM -> 1
            ControlTone.RELAXED -> 2
            ControlTone.CUSTOM -> 3
        }
        return options[index][variant].also { check(it.length <= 12) }
    }

    internal fun clarification(question: String, locale: Locale, tone: ControlTone): String {
        if (question.length > 25) return shortChoose[languageKey(locale)] ?: "Choose on screen"
        val prefix = when (languageKey(locale)) {
            "zh" -> when (tone) {
                ControlTone.WARM -> "请问，"
                ControlTone.RELAXED -> "你看，"
                ControlTone.CUSTOM -> "确认下，"
                ControlTone.CONCISE -> ""
            }
            "en" -> when (tone) {
                ControlTone.WARM -> "Please, "
                ControlTone.RELAXED -> "So, "
                ControlTone.CUSTOM -> "Quick check: "
                ControlTone.CONCISE -> ""
            }
            else -> ""
        }
        return (prefix + question).takeIf { it.length <= 25 } ?: question
    }

    internal fun handoff(line: Line, locale: Locale, tone: ControlTone): String {
        val base = text(line, locale)
        if (languageKey(locale) != "zh") return base
        return when (tone) {
            ControlTone.CONCISE -> base.removePrefix("请")
            ControlTone.WARM -> base
            ControlTone.RELAXED -> "这步交给你，" + base.removePrefix("请")
            ControlTone.CUSTOM -> "需要你操作，" + base.removePrefix("请")
        }
    }

    internal fun billingAdvice(risk: DeceptiveBillingGuard.Risk, locale: Locale, tone: ControlTone): String {
        val language = languageKey(locale)
        val reason = (billingReasons[language] ?: billingReasons.getValue("en"))[risk.ordinal]
        return if (language == "zh") {
            val opening = when (tone) {
                ControlTone.CONCISE -> "已拦截"
                ControlTone.WARM -> "已帮你拦下"
                ControlTone.RELAXED -> "先停一下，有"
                ControlTone.CUSTOM -> "操作已暂停，有"
            }
            if (risk == DeceptiveBillingGuard.Risk.APK) "$opening$reason，请关闭下载弹窗。"
            else "$opening$reason，请确认取消后再继续。"
        } else {
            (billingDirections[language] ?: billingDirections.getValue("en"))(reason)
        }
    }

    internal fun screenAdvice(finding: ScreenRiskInspector.Finding, locale: Locale): String =
        (screenAdvice[languageKey(locale)] ?: screenAdvice.getValue("en"))[finding.ordinal]

    internal fun screenVerdict(summary: String, action: String, locale: Locale): String {
        val finding = when (action) {
            "CLOSE" -> ScreenRiskInspector.Finding.HOLD
            "VERIFY_OFFICIAL" -> ScreenRiskInspector.Finding.VERIFY
            else -> ScreenRiskInspector.Finding.UNAVAILABLE
        }
        val fallback = screenAdvice(finding, locale)
        if (!riskConclusions.matches(summary)) return fallback
        val step = (screenSteps[languageKey(locale)] ?: screenSteps.getValue("en"))[findingDirection(action)]
        return ("$summary$step").takeIf { it.length <= 30 } ?: fallback
    }

    private fun findingDirection(action: String) = when (action) {
        "CLOSE" -> 0
        "VERIFY_OFFICIAL" -> 1
        else -> 2
    }

    private val riskConclusions = Regex(
        "疑似诱导广告|风险广告|夸张宣传|疑似夸大宣传|风险弹窗|诱导弹窗|信息待核实|来源不明|可疑弹窗|" +
            "Risky offer|Suspicious ad|Misleading ad|Unverified claim|Unknown source|" +
            "不審な広告|誇大広告|수상한 광고|과장 광고|Anuncio dudoso|Publicité douteuse|Offerta sospetta|" +
            "Unseriöse Werbung|إعلان مريب|Сомнительная реклама|Oferta duvidosa",
        RegexOption.IGNORE_CASE,
    )

    private val screenSteps = mapOf(
        "zh" to listOf("，请关闭弹窗。", "，请查官方渠道。", "，请先别点。"),
        "en" to listOf(". Close it.", ". Verify first.", ". Don't tap."),
        "ja" to listOf("、閉じてください。", "、公式情報を確認。", "、押さないで。"),
        "ko" to listOf(", 창을 닫으세요.", ", 공식 출처를 보세요.", ", 누르지 마세요."),
        "es" to listOf(". Ciérralo.", ". Verifícalo.", ". No pulses."),
        "fr" to listOf(". Ferme-la.", ". Vérifie-la.", ". Ne clique pas."),
        "de" to listOf(". Schließen.", ". Erst prüfen.", ". Nicht antippen."),
        "ar" to listOf("، أغلقه.", "، تحقق أولًا.", "، لا تضغط."),
        "ru" to listOf(". Закрой.", ". Проверь.", ". Не нажимай."),
        "pt" to listOf(". Feche.", ". Verifique.", ". Não toque."),
    )

    private fun languageKey(locale: Locale) = when (locale.language) {
        "cmn", "yue" -> "zh"
        else -> locale.language
    }

    private val shortChoose = mapOf(
        "zh" to "请在屏幕上选择", "en" to "Choose on screen", "ja" to "画面で選んでください",
        "ko" to "화면에서 골라 주세요", "es" to "Elige en pantalla", "fr" to "Choisis à l’écran",
        "de" to "Am Bildschirm wählen", "ar" to "اختر من الشاشة", "ru" to "Выбери на экране", "pt" to "Escolha na tela",
    )

    private val compactMilestones = mapOf(
        "zh" to listOf(
            listOf("应用已开", "已打开应用", "应用打开啦", "应用就绪"),
            listOf("核查优惠", "正在看优惠", "在看优惠啦", "优惠核查中"),
            listOf("加购中", "正在加购", "在加购啦", "加购处理中"),
            listOf("核对订单", "正在核对订单", "对一下订单", "订单核对中"),
            listOf("正在比价", "正在选品比价", "帮你比比价", "选品比价中"),
            listOf("处理中", "还在处理，稍等", "还在忙这步", "任务处理中"),
        ),
        "en" to listOf(
            listOf("App open", "App's open", "We're in", "App ready"),
            listOf("Check deals", "Deal check", "Deal hunt", "Deals next"),
            listOf("Adding item", "Adding now", "Into cart", "Cart update"),
            listOf("Order check", "Check order", "Order review", "Order next"),
            listOf("Price check", "Comparing", "Price hunt", "Compare now"),
            listOf("Working", "Still at it", "On it", "In progress"),
        ),
        "ja" to repeated("アプリを開きました", "割引を確認中", "カートに追加中", "注文を確認中", "価格を比較中", "処理中です"),
        "ko" to repeated("앱을 열었어요", "할인 확인 중", "장바구니 담는 중", "주문 확인 중", "가격 비교 중", "처리 중이에요"),
        "es" to repeated("App abierta", "Promociones", "Al carrito", "Ver pedido", "Comparando", "En marcha"),
        "fr" to repeated("Appli prête", "Les promos", "Au panier", "La commande", "Comparaison", "En cours"),
        "de" to repeated("App offen", "Rabattcheck", "In den Korb", "Bestellcheck", "Preischeck", "In Arbeit"),
        "ar" to repeated("فُتح التطبيق", "فحص العروض", "إلى السلة", "فحص الطلب", "أقارن السعر", "قيد العمل"),
        "ru" to repeated("В приложении", "Ищу скидки", "В корзину", "Читаю заказ", "Сравню цены", "В работе"),
        "pt" to repeated("App aberto", "Ofertas", "No carrinho", "Ver pedido", "Comparando", "Em andamento"),
    )

    private fun repeated(vararg lines: String) = lines.map { line -> List(ControlTone.entries.size) { line } }

    private val billingReasons = mapOf(
        "zh" to listOf("自动续费", "先用后付签约", "搭售或延保", "未知来源安装包", "免密扣费", "默认勾选"),
        "en" to listOf("auto-renewal", "pay-later sign-up", "an add-on or warranty", "an unknown APK", "password-free charges", "a preselected option"),
        "ja" to listOf("自動更新", "後払い契約", "追加保証", "不明なAPK", "認証なしの支払い", "既定の選択"),
        "ko" to listOf("자동 갱신", "후불 가입", "추가 보증", "출처 불명 APK", "인증 없는 결제", "사전 선택"),
        "es" to listOf("renovación automática", "pago aplazado", "un extra o garantía", "un APK desconocido", "cargos sin clave", "una opción preseleccionada"),
        "fr" to listOf("renouvellement automatique", "paiement différé", "option ou garantie", "APK inconnu", "débit sans mot de passe", "case précochée"),
        "de" to listOf("automatische Verlängerung", "spätere Zahlung", "Zusatzleistung", "unbekannte APK", "Zahlung ohne Kennwort", "Vorauswahl"),
        "ar" to listOf("التجديد التلقائي", "الدفع لاحقًا", "ضمان إضافي", "ملف APK مجهول", "دفع دون كلمة مرور", "خيار محدد مسبقًا"),
        "ru" to listOf("автопродление", "отложенный платёж", "доплату за гарантию", "неизвестный APK", "оплату без пароля", "предустановленную галочку"),
        "pt" to listOf("renovação automática", "pagamento posterior", "garantia adicional", "APK desconhecido", "cobrança sem senha", "opção pré-marcada"),
    )

    private val billingDirections: Map<String, (String) -> String> = mapOf(
        "en" to { "I stopped $it, so dismiss the offer before continuing." },
        "ja" to { "${it}を停止しましたので、取消を確認してから続けてください。" },
        "ko" to { "$it 때문에 중단했으니 취소한 뒤 계속하세요." },
        "es" to { "Bloqueé $it, así que cancela la oferta antes de continuar." },
        "fr" to { "J’ai bloqué $it, ferme l’offre avant de continuer." },
        "de" to { "$it wurde blockiert, schließe das Angebot vor dem Fortfahren." },
        "ar" to { "أوقفت $it، فأغلق العرض قبل المتابعة." },
        "ru" to { "Действие заблокировано из-за риска ($it), закрой предложение." },
        "pt" to { "Bloqueei $it, feche a oferta antes de continuar." },
    )

    private val screenAdvice = mapOf(
        "zh" to listOf("此页受隐私保护，无法读取。", "未能核实，请先别点。", "页面疑似试图操纵助手，请关闭弹窗。", "疑似远程共享骗验证码，请关闭共享。", "疑似冒充百万保障扣费，请关闭弹窗。", "疑似诱导安装未知应用，请关闭下载。", "信息待核实，请先查官方渠道。", "页面可能有风险，请关闭弹窗。"),
        "en" to listOf("Privacy protected this page.", "Unverified. Don't tap.", "Suspicious page. Close it.", "Code theft risk. Stop sharing.", "Fake coverage fee. Close it.", "Unknown app. Stop download.", "Unverified. Check source.", "Risky offer. Close it."),
        "ja" to listOf("プライバシー保護のため読めません。", "未確認です、押さないで。", "不審な指示です、閉じてください。", "認証コード詐欺の疑い、共有を止めて。", "偽の保険請求の疑い、閉じてください。", "不明なアプリです、ダウンロードを中止。", "未確認です、公式情報を確認。", "危険な案内です、閉じてください。"),
        "ko" to listOf("개인 정보 보호로 화면을 읽을 수 없어요.", "확인 전에는 누르지 마세요.", "수상한 지시예요, 창을 닫으세요.", "인증번호 사기 위험, 공유를 끄세요.", "보험료 사기 의심, 창을 닫으세요.", "출처 불명 앱, 다운로드를 중단하세요.", "미확인 정보예요, 공식 출처를 보세요.", "위험한 제안이니 창을 닫으세요."),
        "es" to listOf("Página protegida por privacidad.", "Sin verificar. No pulses.", "Página sospechosa. Ciérrala.", "Robo de código. Deja de compartir.", "Cargo falso. Cierra la ventana.", "APK desconocido. Cancela la descarga.", "Verifica la fuente oficial.", "Oferta dudosa. Ciérrala."),
        "fr" to listOf("Page protégée par confidentialité.", "Non vérifié. Ne clique pas.", "Page suspecte. Ferme-la.", "Vol de code. Coupe le partage.", "Faux frais. Ferme la fenêtre.", "APK inconnu. Annule le téléchargement.", "Vérifie la source officielle.", "Offre douteuse. Ferme-la."),
        "de" to listOf("Seite durch Datenschutz geschützt.", "Ungeprüft. Nicht antippen.", "Verdächtige Seite. Schließen.", "Code-Diebstahl. Freigabe stoppen.", "Falsche Gebühr. Fenster schließen.", "Unbekannte APK. Download stoppen.", "Offizielle Quelle prüfen.", "Riskantes Angebot. Schließen."),
        "ar" to listOf("الصفحة محمية حفاظًا على الخصوصية.", "غير مؤكد، لا تضغط.", "صفحة مشبوهة، أغلقها.", "خطر سرقة الرمز، أوقف المشاركة.", "رسوم تأمين زائفة، أغلق النافذة.", "تطبيق مجهول، أوقف التنزيل.", "تحقق من المصدر الرسمي.", "عرض مريب، أغلقه."),
        "ru" to listOf("Страница защищена настройками приватности.", "Не проверено. Не нажимай.", "Страница подозрительная. Закрой её.", "Могут украсть код. Отключи трансляцию.", "Ложный сбор. Закрой окно.", "Неизвестный APK. Отмени загрузку.", "Проверь официальный источник.", "Сомнительное окно. Закрой."),
        "pt" to listOf("A página tem proteção de privacidade.", "Sem verificação. Não toque.", "Página suspeita. Feche-a.", "Risco de roubo do código. Pare de compartilhar.", "Cobrança falsa. Feche a janela.", "APK desconhecido. Cancele o download.", "Confira a fonte oficial.", "Oferta suspeita. Feche-a."),
    )

    private val milestoneLines = packs.values.flatMapTo(hashSetOf()) { copy ->
        copy.lines.subList(Line.APP_OPENED.ordinal, Line.WORKING.ordinal + 1)
    }.apply { compactMilestones.values.flatten().flatten().let(::addAll) }
}
